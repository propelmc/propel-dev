package dev.propelmc.cli.session

import dev.propelmc.cli.commands.DevOptions
import dev.propelmc.cli.config.PropelTomlException
import dev.propelmc.cli.config.UnsupportedRecipeException
import dev.propelmc.cli.gradle.MetadataResult
import dev.propelmc.cli.instant.BaselineTracker
import dev.propelmc.cli.instant.InstantBanner
import dev.propelmc.cli.instant.InstantLane
import dev.propelmc.cli.ipc.CompanionWire
import dev.propelmc.cli.ipc.TransferResult
import dev.propelmc.cli.propel.PropelApiException
import dev.propelmc.cli.server.BaseSnapshot
import dev.propelmc.cli.sync.StateSync
import dev.propelmc.cli.ui.TerminalUI
import dev.propelmc.cli.ui.TerminalUI.PhaseEnd
import dev.propelmc.cli.util.formatDurationMs
import dev.propelmc.cli.world.SeedWorldTracker
import java.io.IOException

/** What has happened since the last round of the loop. */
internal class Changes(
    /** The files that changed, as the watcher reports them. */
    val files: Set<String> = emptySet(),
    /** Whether one of them is part of the server rather than of the plugin. */
    val server: Boolean = false,
    /** Take a fresh server, whatever changed. */
    val force: Boolean = false,
)

/** The project has no `propelMetadata` task, so there is nothing that a session could run. */
internal class NotAPropelProjectException : Exception()

/**
 * Keeps one server in step with the project. Everything here runs on the session's thread and
 * inside a [TerminalUI.phase], and each round says how its phase ends.
 *
 * A change takes the cheapest way that is certain to be right:
 * 1. **Patch**: only method bodies changed, so [InstantLane] replaces them in the running server.
 * 2. **Swap**: the base snapshot is restored again in the place of the old server.
 * 3. **Replace**: a server from another snapshot, since `propel.toml` changed or the plugin is part
 *    of the snapshot.
 *
 * Whatever fails leaves the session running: with the old server as it was, or with none, and then
 * the next round starts one.
 */
internal class ReloadLoop(
    private val options: DevOptions,
    private val ui: TerminalUI,
    private val planner: Planner,
    private val host: ServerHost,
    private val limits: SessionLimits,
) {
  private val recipe = planner.recipe
  private val build = planner.build

  /** What the server was made for, or the last one was. */
  private var plan: Plan? = null

  /** The snapshot for [plan]. Null when something that is in it has changed since. */
  private var base: BaseSnapshot? = null
  private var server: DevServer? = null

  private val baseline = BaselineTracker()
  private var lane = laneFor(instant = false)

  /** The state whose world has been prepared on disk, and whether to start it over first. */
  private var prepared: DevState? = null
  private var freshWorld = options.freshWorld

  private var announced: List<Pair<String, String>> = emptyList()

  // ── Rounds ──────────────────────────────────────────────────────────

  /** Builds the plugin and starts a server with it. */
  fun start(): PhaseEnd = round { began ->
    when (ui.spin("Building the plugin...") { build.compiled() }) {
      is MetadataResult.Success -> {
        ui.success("Build succeeded", since(began))
        val next = planner.plan()
        if (next != null) replace(next, began) else buildFailed(began)
      }
      MetadataResult.TaskFailed -> buildFailed(began)
      MetadataResult.PluginNotApplied -> {
        if (plan == null) throw NotAPropelProjectException()
        ui.error("The dev.propelmc Gradle plugin is not applied any more")
        PhaseEnd.Waiting
      }
    }
  }

  /** Brings [changes] to the server. */
  fun reload(changes: Changes): PhaseEnd = round { began ->
    take(changes)
    val current = liveServer() ?: return@round start()
    val running = checkNotNull(plan)
    if (changes.force || base == null) {
      if (!lane.compile(current.link)) return@round PhaseEnd.Waiting
    } else {
      val otherwise = if (running.isNative) "building a new snapshot" else "taking a fresh server"
      lane.runOrEscalate(current.link, running.metadata, baseline, began, otherwise)?.let {
        return@round it
      }
    }
    update(current, began)
  }

  /** Throws the dev world away, and has a fresh server begin with a new one. */
  fun resetWorld(changes: Changes): PhaseEnd = round { began ->
    take(changes)
    val current = liveServer()
    if (current == null) {
      freshWorld = true
      return@round start()
    }
    if (!lane.compile(current.link)) return@round PhaseEnd.Waiting
    freshWorld = true
    try {
      update(current, began)
    } finally {
      // It did not come to it, so the world stays until somebody asks again.
      if (server === current) freshWorld = false
    }
  }

  private fun take(changes: Changes) {
    build.changed(changes.files)
    if (changes.force) build.refresh()
    if (changes.server) {
      recipe.reload()
      base = null
    }
  }

  /** Puts a server with the build as it is now in the place of [current]. */
  private fun update(current: DevServer, began: Long): PhaseEnd {
    val next = planner.plan()
    if (next == null) {
      current.link.sendStatus(CompanionWire.STATE_ERROR, message = "Build failed")
      return buildFailed(began)
    }
    return if (base != null && next.runsOnServerOf(plan)) swap(current, next, began)
    else replace(next, began)
  }

  private fun buildFailed(began: Long): PhaseEnd {
    ui.error("Build failed", since(began))
    return PhaseEnd.Waiting
  }

  /**
   * Looks after the server between two rounds, and prints nothing. False when it is gone: then a
   * round with [reportCrash] follows.
   */
  fun isServerWell(): Boolean = server?.let(::isThere) ?: true

  /** The round that follows when the server was not well. */
  fun reportCrash(): PhaseEnd {
    ui.error("The server stopped unexpectedly")
    drop(server)
    ui.status("What changed in the world since the last reload is lost")
    ui.status("The next save starts a new server, and so does 's'")
    return PhaseEnd.Waiting
  }

  /** Saves the world and ends the server. */
  fun close() {
    val current = server
    server = null
    if (current == null) return host.kill(null)
    ui.block {
      try {
        save(current, limits.finalSaveMs)
      } finally {
        host.kill(current)
      }
      success("Server stopped")
    }
  }

  /**
   * Runs one round. What goes wrong with Propel, the recipe or a file is said here, and the session
   * waits for a change that puts it right.
   */
  private fun round(work: (began: Long) -> PhaseEnd): PhaseEnd {
    val problems =
        try {
          return work(System.currentTimeMillis())
        } catch (e: PropelTomlException) {
          ui.error("${e.origin} has ${if (e.problems.size == 1) "a problem" else "problems"}")
          e.problems
        } catch (e: UnsupportedRecipeException) {
          ui.error(e.message.orEmpty())
          emptyList()
        } catch (e: IOException) {
          // An interrupt breaks off whatever is being read or sent. It is no error.
          if (Thread.interrupted()) throw InterruptedException().initCause(e)
          (e as? PropelApiException)?.logTail?.forEach(ui::serverLog)
          ui.error(e.message ?: e.javaClass.simpleName)
          (e as? PropelApiException)?.problems.orEmpty()
        }
    problems.forEach(ui::status)
    server?.let {
      it.link.sendStatus(CompanionWire.STATE_ERROR, message = "Reload failed")
      sayItStays(it)
    }
    return PhaseEnd.Waiting
  }

  private fun sayItStays(current: DevServer) =
      ui.status(
          if (current.isPluginStopped) "The old server goes on, but without the plugin"
          else "The server goes on as it is"
      )

  // ── Servers ─────────────────────────────────────────────────────────

  /** The server, if it is there. Forgets one that is not. */
  private fun liveServer(): DevServer? {
    val current = server ?: return null
    if (isThere(current)) return current
    drop(current)
    return null
  }

  private fun isThere(current: DevServer) = current.seemsUp || host.recover(current)

  private fun drop(current: DevServer?) {
    server = null
    baseline.reset()
    host.kill(current)
  }

  /** The same snapshot again, in the place of [current]. */
  private fun swap(current: DevServer, next: Plan, began: Long): PhaseEnd {
    if (!takeState(next)) return PhaseEnd.Waiting
    return serve(next, began) {
      server = null
      baseline.reset()
      try {
        host.reset(current)
      } catch (e: IOException) {
        host.kill(current)
        throw e
      }
    }
  }

  /**
   * A server from the snapshot for [next], in the place of the current one if there is one. That
   * one stays as long as it can: until its state is needed, which natively is in the snapshot, or
   * until Propel has no room for both.
   */
  private fun replace(next: Plan, began: Long): PhaseEnd {
    if (next.isNative && !takeState(next)) return PhaseEnd.Waiting
    var snapshot = base?.takeIf { next.runsOnServerOf(plan) } ?: prepareBaseBeside(server, next)
    if (!next.isNative && !takeState(next)) return PhaseEnd.Waiting
    if (snapshot == null) {
      drop(server)
      host.dispose()
      snapshot = prepareBase(next)
    }
    return serve(next, began) {
      drop(server)
      base = snapshot
      host.spawn(snapshot, next)
    }
  }

  /** The state is here and ready for [next]. False when the old server has to stay. */
  private fun takeState(next: Plan): Boolean {
    if (server?.let(::handOver) == false) return false
    prepareWorld(next)
    return true
  }

  /** The snapshot, or null when there is no room to build it as long as [current] runs. */
  private fun prepareBaseBeside(current: DevServer?, next: Plan): BaseSnapshot? =
      try {
        prepareBase(next)
      } catch (e: PropelApiException) {
        if (current == null || e.code != PropelApiException.CAPACITY_EXHAUSTED) throw e
        ui.warning("There is no room for this beside the old server, which stops first")
        null
      }

  private fun prepareBase(next: Plan): BaseSnapshot {
    val began = System.currentTimeMillis()
    val snapshot =
        ui.spin("Preparing the base snapshot...") {
          host.snapshot(next.serverRecipe(), next.metadata, next.selection) { progress ->
            progress.msg?.let { ui.spinSubstatus("${progress.phase}: $it") }
          }
        }
    ui.success(
        if (snapshot.snapshot.cached) "Base snapshot found" else "Base snapshot built",
        since(began),
    )
    return snapshot
  }

  private fun serve(next: Plan, began: Long, start: () -> DevServer): PhaseEnd {
    val starting = System.currentTimeMillis()
    val fresh = ui.spin("Starting the server...", start)
    server = fresh
    plan = next
    lane = laneFor(options.instant && next.hasCompanion)
    ui.success("Server started", since(starting))
    if (next.hasCompanion && !deploy(fresh, next)) return PhaseEnd.Waiting

    if (next.hasCompanion) {
      fresh.state = next.state
      lane.confirmFullSwap(baseline)
      fresh.companion?.sendDeployComplete()
    }
    val total = since(began)
    fresh.link.sendStatus(CompanionWire.STATE_READY, duration = total)
    ui.totalTime(total)
    announce(fresh, next)
    return PhaseEnd.Watching
  }

  /** Brings the state and the plugin to [fresh]. False when the plugin does not run there. */
  private fun deploy(fresh: DevServer, next: Plan): Boolean {
    val began = System.currentTimeMillis()
    val companion =
        checkNotNull(fresh.companion) { "only a server with a companion is deployed to" }
    val failure =
        ui.spin("Loading ${next.metadata.pluginName}...") {
          val deployer = Deployer(options.projectDir, companion, next.state, limits)
          if (next.isNative) deployer.check(next.metadata)
          else deployer.deploy(next.recipe, next.metadata)
        }
    if (Thread.interrupted()) throw InterruptedException()
    if (failure == null) {
      ui.success("${next.metadata.pluginName} loaded", since(began))
      return true
    }
    companion.sendStatus(CompanionWire.STATE_ERROR, message = failure.problem)
    companion.sendDeployFailed()
    ui.error(failure.problem, since(began))
    failure.hint?.let(ui::status)
    if (!fresh.seemsUp) drop(fresh)
    return false
  }

  // ── The state ───────────────────────────────────────────────────────

  private fun prepareWorld(next: Plan) {
    if (!next.hasCompanion) return // Nothing could ever be saved there.
    val state = next.state
    val fresh = freshWorld
    if (!fresh && state.isSameWorldAs(prepared)) return
    val found = if (fresh) state.reset() else state.prepare()
    freshWorld = false
    prepared = state
    // What the old server has is not to be brought into the new world.
    if (fresh) server?.state = null
    when (found) {
      SeedWorldTracker.State.SEEDED ->
          ui.success("World '${state.world.name}' copied from ${state.world.seedPath}")
      SeedWorldTracker.State.NEW -> ui.success("World '${state.world.name}' starts fresh")
      SeedWorldTracker.State.DRIFTED -> ui.warning(SeedWorldTracker.DRIFT_MESSAGE)
      SeedWorldTracker.State.KEPT -> {}
    }
  }

  /** Saves what [current] has before it goes. False when it has to stay. */
  private fun handOver(current: DevServer): Boolean = freshWorld || save(current, limits.saveMs)

  /**
   * Fetches the world, the players and the plugin's data from [current]. False when they arrived
   * but could not be put away: then nothing may take that server's place.
   *
   * A server that does not answer at all is different. It may never do so again, as with a plugin
   * that blocks the main thread, and the fix for that is what the developer is trying to load.
   */
  private fun save(current: DevServer, timeoutMs: Long): Boolean {
    val state = current.state ?: return true
    val companion = current.companion ?: return true
    val began = System.currentTimeMillis()
    companion.sendStatus(CompanionWire.STATE_SAVING)
    current.isPluginStopped = true
    val result =
        ui.spin("Saving the world...") {
          try {
            StateSync(state.store, companion, timeoutMs).pull(state.scope)
          } catch (e: IOException) {
            if (Thread.interrupted()) throw InterruptedException().initCause(e)
            TransferResult.Failed(e.message ?: e.javaClass.simpleName)
          }
        }
    when (result) {
      is TransferResult.Ok -> {
        ui.success("World saved", since(began))
        if (result.value.skipped.isNotEmpty()) {
          ui.warning("Left out, as no other system could read it: ${result.value.skipped.first()}")
        }
      }
      is TransferResult.Failed -> {
        ui.error("The world could not be saved: ${result.message}")
        companion.sendStatus(CompanionWire.STATE_ERROR, message = "The world could not be saved")
        sayItStays(current)
        return false
      }
      TransferResult.TimedOut,
      TransferResult.ServerExited ->
          ui.warning(
              "The server did not save its world. What changed since the last reload is lost"
          )
    }
    return true
  }

  // ── What to say ─────────────────────────────────────────────────────

  private fun laneFor(instant: Boolean) =
      InstantLane(build.gradle, ui, instant) { build.metadata().metadataOrNull }

  /** Where to play and how changes get there, whenever that is news. */
  private fun announce(fresh: DevServer, next: Plan) {
    val banner = lane.bannerState(fresh.link)
    val mode = next.selection.mode.name.lowercase()
    val lines =
        listOf(
            "Server:" to host.addressOf(fresh).toString(),
            "Plugin:" to "${next.metadata.pluginName} ${next.metadata.version}",
            "Mode:" to
                mode +
                    (if (banner == InstantBanner.Armed) " + instant" else "") +
                    next.selection.reason?.let { " ($it)" }.orEmpty(),
        )
    if (lines == announced) return
    announced = lines
    ui.nextSection()
    for ((label, value) in lines) ui.info(label, value)
    if (next.hasCompanion && banner is InstantBanner.Unavailable) {
      ui.warning("Instant is not available: ${banner.reason}. Every change takes a full reload")
    }
    if (!next.hasCompanion) ui.warning("The world starts over with every change in this mode")
  }

  private fun since(began: Long) = formatDurationMs(System.currentTimeMillis() - began)
}
