package dev.propelmc.companion

import dev.propelmc.companion.CompanionSocketServer.StatusUpdate
import dev.propelmc.companion.host.FreeMemory
import dev.propelmc.companion.host.HostLoadReport
import dev.propelmc.companion.host.HostLoadRequest
import dev.propelmc.companion.host.HostLoadResult
import dev.propelmc.companion.host.HostLoadStatus
import dev.propelmc.companion.host.HostNotRunning
import dev.propelmc.companion.host.InnerPluginHost
import dev.propelmc.companion.host.LoopbackPorts
import dev.propelmc.companion.host.UnsupportedPaperVersionException
import java.io.File
import java.io.IOException
import java.util.logging.Level
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.NamedTextColor
import org.bukkit.plugin.java.JavaPlugin

/**
 * Handles the CLI's socket messages on the server main thread: `status` updates (chat broadcast,
 * save-protection window, world saves), `load` requests (dispatch to [InnerPluginHost]), instant
 * patches and world operations, each answered via [ipc]. `PropelDevCompanionPlugin` hops incoming
 * messages from the socket reader thread onto the main thread before they reach this class, so all
 * mutable state here is main-thread-confined.
 *
 * [hostProvider] builds the [InnerPluginHost] (probing Paper internals) on the first load request
 * rather than at companion startup. In native mode no load request ever arrives, so a companion on
 * a Paper version the probe refuses still serves everything else. The host is memoized on first
 * success; a failed init answers every request with a failed report and the companion keeps
 * running.
 */
class CompanionMessageHandler(
    private val plugin: JavaPlugin,
    private val hostProvider: () -> InnerPluginHost,
    private val ipc: CompanionIpc,
    private val serverRoot: File = plugin.dataFolder.absoluteFile.parentFile.parentFile,
    /**
     * Builds the [InstantSwapper] on the first patch request, memoized after. Injected like every
     * other collaborator so the applied/failed answer paths are reachable in tests — the real one
     * needs a live agent and a live plugin classloader, which no test can stand up.
     */
    private val instantSwapperProvider: () -> InstantSwapper = { InstantSwapper(plugin.logger) },
    /**
     * Builds the [WorldRefresher] on the first world request, memoized after. Worlds live in the
     * server root.
     */
    private val worldRefresherProvider: () -> WorldRefresher = {
      WorldRefresher(plugin, serverRoot)
    },
    /** Who waits for the plugin to load. */
    private val loginLatch: DeployLoginLatch =
        DeployLoginLatch(plugin.server.pluginManager, plugin.logger),
    /** Starts the plugins that are there before the dev world is, once all files have come. */
    private val beforeWorld: () -> Unit = {},
    /** Which plugins the server has and does not run. */
    private val notRunning: () -> List<HostNotRunning> = { emptyList() },
    private val loopbackPorts: () -> List<Int> = LoopbackPorts::find,
    /** Which others have data that nobody keeps, beside the developer's plugin of a name. */
    private val unkept: (plugin: String) -> List<String> = { emptyList() },
) {
  companion object {
    /** Streamed stage sent when a load request is accepted for dispatch. */
    const val STAGE_LOADING = "loading"

    // Build-state wire values carried by the CLI's `status` message (mirror of the CLI's
    // CompanionWire.STATE_*; the modules share no code).
    private const val STATE_SAVING = "saving"
    private const val STATE_BUILDING = "building"
    private const val STATE_READY = "ready"
    private const val STATE_ERROR = "error"
  }

  private var instantSwapper: InstantSwapper? = null
  private var worldRefresher: WorldRefresher? = null
  private var agentWarningLogged = false

  // Lazily built by [resolveHost] on the first load request. Null until then (native mode never
  // reaches it). After a failed init, [hostInitError] holds the message and every subsequent
  // request
  // is answered with a failed report instead of re-probing.
  private var host: InnerPluginHost? = null
  private var hostInitError: String? = null

  /**
   * The host if it was ever built, so the companion can disable its plugin when the server stops.
   */
  val hostOrNull: InnerPluginHost?
    get() = host

  /**
   * True while this server's world is no longer authoritative: either the save is in progress, or
   * the CLI has moved on and any further edit would be lost when the next server takes over.
   * Consumed by [SaveProtectionListener] to cancel block edits for the whole window.
   */
  var blockWorldEdits: Boolean = false
    private set

  private val prefix: Component =
      Component.text().append(Component.text("Propel Dev ", NamedTextColor.AQUA)).build()

  // ── Build status (`status` messages) ───────────────────────────────

  /**
   * Applies one CLI build-state update. The CLI sends these on state transitions only, so every
   * received update broadcasts. `saving` additionally performs the world save and answers with
   * `saveComplete`.
   */
  fun handleStatus(update: StatusUpdate) {
    blockWorldEdits = update.state == STATE_SAVING
    when (update.state) {
      STATE_SAVING -> {
        broadcast(Component.text("Saving world...", NamedTextColor.GOLD))
        performSave()
      }
      STATE_BUILDING -> broadcast(Component.text("Rebuilding...", NamedTextColor.YELLOW))
      STATE_READY -> {
        broadcast(
            Component.text("Ready ${update.duration.orEmpty()}".trimEnd(), NamedTextColor.GREEN)
        )
      }
      STATE_ERROR -> {
        val message = update.message ?: "Build error"
        broadcast(Component.text(message, NamedTextColor.RED))
      }
      else -> plugin.logger.fine("Unknown status state: ${update.state}")
    }
  }

  // ── Load requests (`load` messages) ────────────────────────────────

  /**
   * Builds the host on first use, memoizing the result. On a failed init the companion itself stays
   * up (status broadcasts and save protection keep working even where loading can't), and EVERY
   * request — not just the first — is answered with a failed report echoing its own requestId: the
   * CLI's waiter filters results by requestId, so an unanswered request would surface as a generic
   * timeout instead of the real failure.
   */
  private fun resolveHost(request: HostLoadRequest): InnerPluginHost? {
    host?.let {
      return it
    }
    hostInitError?.let { message ->
      sendInitFailure(request, message)
      return null
    }
    val message =
        try {
          return hostProvider().also { host = it }
        } catch (e: UnsupportedPaperVersionException) {
          checkNotNull(e.message)
        } catch (
            @Suppress("TooGenericExceptionCaught") // Anything the probe or the host's constructor
            // throws must reach the CLI as a failed report; escaping into the dispatch would leave
            // the request unanswered and the CLI staring at a timeout.
            e: Exception) {
          plugin.logger.severe(e.stackTraceToString())
          "The plugin host failed to initialize: ${e.javaClass.simpleName}: ${e.message}"
        }
    plugin.logger.severe(message)
    hostInitError = message
    sendInitFailure(request, message)
    return null
  }

  private fun sendInitFailure(request: HostLoadRequest, message: String) {
    ipc.sendReport(
        HostLoadReport(
            requestId = request.requestId,
            status = HostLoadStatus.FAILED,
            durationMs = 0,
            pluginName = request.pluginName,
            message = message,
        )
    )
  }

  fun handleLoadRequest(request: HostLoadRequest) {
    ipc.sendLoadProgress(request.requestId, STAGE_LOADING)
    if (request.isOfServer) return answer(request, whatBecameOf(request.pluginName))
    val host = resolveHost(request) ?: return

    if (!agentWarningLogged && AgentAccess.instrumentation() == null) {
      plugin.logger.warning(
          "Propel Dev agent not loaded: instant patches are off; structural reloads still work."
      )
    }
    agentWarningLogged = true

    answer(request, host.handleRequest(request))
  }

  /** The server has tried to load this one itself, and only its log says when that failed. */
  private fun whatBecameOf(pluginName: String): HostLoadResult {
    val loaded = plugin.server.pluginManager.getPlugin(pluginName)
    return when {
      loaded == null ->
          HostLoadResult.Failed("the server did not load '$pluginName'; see its log", 0)
      !loaded.isEnabled ->
          HostLoadResult.Failed(
              "'$pluginName' did not enable; see the server log for its exception",
              0,
          )
      else -> HostLoadResult.Ok(pluginName, 0)
    }
  }

  private fun answer(request: HostLoadRequest, result: HostLoadResult) {
    ipc.sendReport(reportFor(request, result))
    when (result) {
      is HostLoadResult.Ok ->
          broadcast(Component.text("${result.pluginName} loaded!", NamedTextColor.GREEN))
      is HostLoadResult.Failed ->
          broadcast(Component.text("Load failed: ${result.message}", NamedTextColor.RED))
    }
  }

  // ── The deploy (`deployComplete` / `deployFailed` messages) ────────

  /** The CLI has pushed the state, loaded the world and seen the plugin load: players may join. */
  fun handleDeployComplete() = loginLatch.complete()

  /**
   * There is nothing to join: turns away whoever waits, and whoever comes before the next build.
   */
  fun handleDeployFailed() = loginLatch.fail()

  // ── Instant swaps (`instantSwap` messages) ─────────────────────────

  /**
   * Applies an instant patch (in-place class redefinition) to the live plugin and answers with an
   * `instantReport`. Refusals are cheap and honest — the CLI falls through to a structural reload
   * with the reason surfaced.
   */
  fun handleInstantSwap(request: HostInstantSwapRequest) {
    fun answer(
        status: HostInstantSwapStatus,
        patched: Int = 0,
        appliedClasses: List<String> = emptyList(),
        reason: String? = null,
    ) {
      ipc.sendInstantReport(
          HostInstantSwapReport(
              requestId = request.requestId,
              status = status,
              patched = patched,
              appliedClasses = appliedClasses,
              reason = reason,
          )
      )
    }

    val target = resolveInstantTarget(request.pluginName)
    if (target == null) {
      answer(HostInstantSwapStatus.REFUSED, reason = "plugin ${request.pluginName} is not loaded")
      return
    }
    val swapper = instantSwapper ?: instantSwapperProvider().also { instantSwapper = it }

    // Last-resort net for the whole patch pipeline, mirroring the load path's. The CLI blocks on a
    // report; anything that escapes here would strand it until timeout and surface as "no patch
    // answer from the companion", burying the real cause in a scheduler stack trace.
    val outcome =
        try {
          swapper.apply(request, target.classLoader, target.sourceFallbackAllowed)
        } catch (@Suppress("TooGenericExceptionCaught") e: Throwable) {
          plugin.logger.log(Level.WARNING, "Instant swap failed unexpectedly", e)
          InstantSwapper.Outcome.Failed("${e.javaClass.simpleName}: ${e.message}")
        }

    when (outcome) {
      is InstantSwapper.Outcome.Applied -> {
        answer(
            HostInstantSwapStatus.OK,
            patched = outcome.patched,
            appliedClasses = outcome.appliedClasses,
        )
        broadcast(Component.text("${request.pluginName} patched!", NamedTextColor.GREEN))
      }
      is InstantSwapper.Outcome.Refused ->
          answer(HostInstantSwapStatus.REFUSED, reason = outcome.reason)
      is InstantSwapper.Outcome.Failed ->
          answer(HostInstantSwapStatus.FAILED, reason = outcome.reason)
    }
  }

  // ── World refresh (`worldRefresh` / `worldWarmup` messages) ────────

  /**
   * Loads (or reloads) the synced dev world as a secondary world and answers with a `worldReport`.
   * The CLI sequences this strictly before the host-load of the new build; the handler just runs
   * the primitive and reports honestly — a failure is answered, never silence, so the CLI's waiter
   * gets the real cause instead of a timeout.
   */
  fun handleWorldRefresh(request: HostWorldRefreshRequest) {
    answerWorldReport(request.requestId, HostWorldOp.REFRESH, request.worldName) {
      beforeWorld()
      it.refresh(request.worldName, request.generation)
    }
  }

  /** Runs the throwaway-world warmup (JIT-warms the world-load path) and answers likewise. */
  fun handleWorldWarmup(request: HostWorldWarmupRequest) {
    answerWorldReport(request.requestId, HostWorldOp.WARMUP, WorldRefresher.WARMUP_WORLD_NAME) {
      it.warmup()
    }
  }

  private fun answerWorldReport(
      requestId: String,
      op: HostWorldOp,
      /** The world the request named — the fallback when a throw leaves us no outcome to read. */
      requestedWorldName: String,
      operation: (WorldRefresher) -> WorldRefresher.Outcome,
  ) {
    // Same last-resort net as the load and patch paths: the CLI blocks on this report, and a
    // world API throw escaping here would strand it until timeout with the cause buried in a
    // scheduler stack trace. The provider sits inside the net too — a failed construction must
    // be answered like any other failure.
    val outcome =
        try {
          val refresher = worldRefresher ?: worldRefresherProvider().also { worldRefresher = it }
          operation(refresher)
        } catch (@Suppress("TooGenericExceptionCaught") e: Throwable) {
          plugin.logger.log(Level.WARNING, "World ${op.name.lowercase()} failed unexpectedly", e)
          WorldRefresher.Outcome.Failed(
              requestedWorldName,
              "${e.javaClass.simpleName}: ${e.message}",
              0,
          )
        }
    val report =
        when (outcome) {
          is WorldRefresher.Outcome.Ok ->
              HostWorldReport(
                  requestId = requestId,
                  status = HostWorldOpStatus.OK,
                  op = op,
                  worldName = outcome.worldName,
                  durationMs = outcome.durationMs,
                  reloaded = outcome.reloaded,
              )
          is WorldRefresher.Outcome.Failed ->
              HostWorldReport(
                  requestId = requestId,
                  status = HostWorldOpStatus.FAILED,
                  op = op,
                  worldName = outcome.worldName,
                  durationMs = outcome.durationMs,
                  message = outcome.message,
              )
        }
    ipc.sendWorldReport(report)
  }

  /** What a patch needs to know about the live plugin it targets. */
  private class InstantTarget(
      val classLoader: ClassLoader,
      /** See [InstantSwapper.apply]. */
      val sourceFallbackAllowed: Boolean,
  )

  /**
   * The live plugin named [pluginName]: the one the host loaded, or in native mode the one Paper
   * loaded itself.
   *
   * Null whenever that plugin isn't running here: a request naming someone else, or a plugin that
   * is loaded but disabled (its classes may be resident, but patching a plugin the server has shut
   * down is never what the CLI vouched for). Answering with the wrong loader would push the honest
   * "not loaded" refusal down into the swapper, which can only report it as the misleading "no load
   * record".
   *
   * The host applies no define-time rewrite of its own, so a hosted plugin may always use the
   * source-bytes fallback. A native plugin may only when it declares an `api-version`: without one
   * Paper treats it as legacy and Commodore's rewrite is semantic, not just a re-encode.
   */
  private fun resolveInstantTarget(pluginName: String): InstantTarget? {
    val hosted = host?.current()
    if (hosted != null) {
      return if (hosted.name == pluginName && hosted.isEnabled) {
        InstantTarget(hosted.javaClass.classLoader, sourceFallbackAllowed = true)
      } else null
    }
    val native =
        plugin.server.pluginManager.getPlugin(pluginName)?.takeIf { it.isEnabled } ?: return null
    @Suppress("DEPRECATION") // getPluginMeta is newer than some servers native mode runs on
    val declaresApiVersion = native.description.apiVersion != null
    return InstantTarget(native.javaClass.classLoader, sourceFallbackAllowed = declaresApiVersion)
  }

  /** Maps a host result onto the wire report, echoing the id the CLI's waiter matches on. */
  private fun reportFor(request: HostLoadRequest, result: HostLoadResult): HostLoadReport =
      when (result) {
        is HostLoadResult.Ok ->
            HostLoadReport(
                requestId = request.requestId,
                status = HostLoadStatus.OK,
                durationMs = result.durationMs,
                pluginName = result.pluginName,
                notRunning = othersNotRunning(request),
                loopbackPorts = loopbackPorts(),
                unkept = unkept(request.pluginName),
                freeMemoryMib = FreeMemory.mib(),
            )
        is HostLoadResult.Failed ->
            HostLoadReport(
                requestId = request.requestId,
                status = HostLoadStatus.FAILED,
                durationMs = result.durationMs,
                pluginName = request.pluginName,
                message = result.message,
                failedDependency = result.failedDependency,
                notRunning = othersNotRunning(request),
            )
      }

  private fun othersNotRunning(request: HostLoadRequest) =
      notRunning().filter { it.name != request.pluginName }

  // ── Helpers ────────────────────────────────────────────────────────

  private fun performSave() {
    try {
      plugin.server.savePlayers()
      WorldSaver(plugin.server).save(plugin.server.worlds)
      ipc.sendSaveComplete()
    } catch (e: IOException) {
      // No saveComplete on failure — the CLI's wait times out and proceeds.
      plugin.logger.warning("Failed to save: ${e.message}")
    }
  }

  private fun broadcast(message: Component) {
    val full = Component.text().append(prefix).append(message).build()
    for (player in plugin.server.onlinePlayers) {
      player.sendMessage(full)
    }
  }
}
