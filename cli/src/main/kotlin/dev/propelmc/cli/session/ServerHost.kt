package dev.propelmc.cli.session

import dev.propelmc.cli.config.PluginSplit
import dev.propelmc.cli.config.PropelTomlRules
import dev.propelmc.cli.config.RecipeSynthesizer
import dev.propelmc.cli.gradle.ProjectMetadata
import dev.propelmc.cli.ipc.CompanionClient
import dev.propelmc.cli.ipc.CompanionClient.ConnectOutcome
import dev.propelmc.cli.ipc.CompanionEndpoint
import dev.propelmc.cli.propel.Blob
import dev.propelmc.cli.propel.BuildProgress
import dev.propelmc.cli.propel.Instance
import dev.propelmc.cli.propel.PropelApiException
import dev.propelmc.cli.propel.PropelClient
import dev.propelmc.cli.propel.PropelException
import dev.propelmc.cli.propel.PropelUnreachableException
import dev.propelmc.cli.propel.SpawnRequest
import dev.propelmc.cli.server.BaseSnapshot
import dev.propelmc.cli.server.BaseSnapshots
import dev.propelmc.cli.server.Builder
import dev.propelmc.cli.server.LocalInputException
import dev.propelmc.cli.server.ServerMetadata
import dev.propelmc.cli.ui.TerminalUI
import dev.propelmc.cli.util.rethrowInterrupt
import java.io.File
import java.io.IOException
import java.nio.file.Path
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean

/** How long a session waits for what, in milliseconds. Tests wait less. */
internal class SessionLimits(
    /** For the companion to answer. It is up in the snapshot already. */
    val connectMs: Long = 20_000,
    /** For the server to answer after a restore. */
    val readyMs: Long = 60_000,
    /** For another server to make room. */
    val capacityMs: Long = 15_000,
    /**
     * For the state and the build to arrive, for the world to load, and for the plugin to. Also for
     * the plugins of a snapshot that is made in layers.
     */
    val deployMs: Long = 60_000,
    /** For the world to be saved before a reload, and compared to what is here. */
    val saveMs: Long = 30_000,
    /** For the same at the end of the session, while somebody waits for their prompt. */
    val finalSaveMs: Long = 15_000,
    /** For everything that happens after Ctrl-C. */
    val shutdownMs: Long = 25_000,
    /** For the server to be ended when [shutdownMs] was not enough. */
    val lastKillMs: Long = 3_000,
    /** Between two looks at whether the server is still there. */
    val watchMs: Long = 500,
)

/** A server that Propel started, but that the session cannot use. The message is for the user. */
internal class ServerStartException(message: String) : IOException(message)

/**
 * Propel's side of a session: the base snapshot, and the one server restored from it at any time.
 *
 * Servers go by two names that only this project uses: the session's has one, and one that a
 * snapshot is made in has the other, as both may be there at a time. So the session can end a
 * server whose id it never learned, because the call that started it was interrupted, and one that
 * an earlier session left behind.
 */
internal class ServerHost(
    private val projectDir: File,
    private val ui: TerminalUI,
    private val limits: SessionLimits,
    private val snapshots: BaseSnapshots,
    /** Where its servers are reached. Closed with this. */
    val ports: ServerPorts,
    private val connect: () -> PropelClient,
) : AutoCloseable {
  private val names = nameOf(projectDir).let { listOf(it, "$it-next") }

  /** The one of the [names] that the session's server has, or that the next one gets. */
  @Volatile private var name = names.first()

  /** The other one. */
  private val spareName
    get() = names.first { it != name }

  private val token = ServerMetadata.newToken()
  @Volatile private var client = connect()

  /**
   * Snapshots that this session had built for one server each, and has not removed yet. Only those:
   * any other one may be the developer's, or serve the next session.
   */
  private val disposable = mutableSetOf<String>()
  private val reported = mutableSetOf<String>()

  /** The server that started before anybody knew whether it is the one, until that is known. */
  @Volatile private var early: EarlyStart? = null

  /**
   * The server that the last [snapshot] was made in, which goes by the [spareName] and is as good
   * as one restored from it. The next [spawn] takes it over.
   */
  @Volatile private var successor: Instance? = null

  val tuning
    get() = snapshots.tuning

  /**
   * Makes the layer 0 of [BaseSnapshot.toWarm] while a server runs. Whatever the session itself
   * wants of Propel comes first, so a [snapshot] that is not made on that very layer ends it, and
   * so does a [spawn].
   */
  val warmer =
      BackgroundLayerWarmer(limits.capacityMs) { order, onProgress ->
        snapshots.warm(client, order, onProgress)
      }

  /** Whether the session has had a server, so that another snapshot is for a change. */
  private var hasServed = false

  /** The last snapshot, if the next session may start from it. */
  private var worthKeeping: String? = null

  /**
   * The snapshots that this session has had Propel take into memory, where the next server needs
   * none but its own. What was made for a server that never came stays until then, as the next try
   * wants it.
   */
  private val loaded = mutableSetOf<String>()

  init {
    // Before anything needs their room. Only a session that was killed has left one.
    untitledNameOf(projectDir).let { listOf(it, "$it-next") }.forEach(::discard)
  }

  // ── The early server ────────────────────────────────────────────────

  /**
   * Has a server start for [plan] before anybody knows whether it is the right one, if Propel still
   * has the snapshot for it. The next [snapshot] and [spawn] take it over if it is. Otherwise it
   * ends with [discardUnused]. Only for a session that has no server.
   */
  fun startEarly(plan: Plan) {
    val propel = client
    early =
        EarlyStart(plan, look = { look(propel, plan) }) {
              names.forEach(propel::killInstance) // What an earlier session left behind.
              spawn(propel, it.base, plan, capacityMs = 0)
            }
            .begin()
  }

  /** Only reads: for a guess, Propel is never to build anything or to ask anybody else. */
  private fun look(client: PropelClient, plan: Plan): EarlyStart.Found? =
      remembered(plan).firstNotNullOfOrNull { known ->
        snapshots.look(client, known)?.let { EarlyStart.Found(known.digest, it) }
      }

  private fun remembered(plan: Plan) =
      snapshots.remembered(plan.serverRecipe(), plan.metadata, plan.selection)

  /**
   * What the early server starts from, if that is what [plan] needs. Looks at the files again, as
   * the build may have changed one that goes into the snapshot, such as a sibling project's jar.
   * One that each server gets may have changed as well, which makes no difference to this one yet.
   */
  private fun snapshotOfEarly(plan: Plan): BaseSnapshot? {
    val found = early?.found() ?: return null
    return remembered(plan)
        .find { it.digest == found.digest && it.devWorld == found.base.devWorld }
        ?.let { found.base.copy(toInstall = it.waiting.orEmpty()) }
  }

  /** Makes the early server the session's, if there is one and it is of any use. */
  private fun adoptEarly(): DevServer? {
    val instance = early?.server()
    if (instance != null) {
      try {
        return attach(instance, withCompanion = true).also {
          early = null
          worthKeeping = instance.snapshot
        }
      } catch (e: IOException) {
        e.rethrowInterrupt() // Otherwise the next one may do better.
      }
    }
    discardEarly()
    return null
  }

  /** Returns once no more comes of it, either. */
  private fun discardEarly() {
    val start = early ?: return
    val mayRun = start.cancel()
    early = null
    if (!mayRun) return
    start.found()?.let { loaded += it.base.snapshot.id }
    discard(name)
  }

  private fun discard(server: String) {
    try {
      client.killInstance(server)
    } catch (_: PropelUnreachableException) {
      // No server survives its daemon, and nobody has heard of this one.
    } catch (e: PropelException) {
      sayItStays(e)
    }
  }

  // ── The server that a snapshot was made in ──────────────────────────

  /** Makes it the session's, if there is one and it is of any use. */
  private fun adoptSuccessor(base: BaseSnapshot): DevServer? {
    val next = successor ?: return null
    try {
      client.killInstance(name) // Its players were not handed over, so it has nothing to wait for.
      // It knows the token that it was made with, which is in the snapshot.
      client.setMetadata(next.id, ServerMetadata.of(token, base.devWorld))
      return attach(next, withCompanion = true).also {
        name = spareName
        successor = null
        worthKeeping = base.snapshot.id
        dispose(except = base.snapshot.id)
      }
    } catch (e: IOException) {
      e.rethrowInterrupt() // Otherwise one that is restored from the snapshot may do better.
    }
    discardSuccessor()
    return null
  }

  private fun discardSuccessor() {
    if (successor == null) return
    successor = null
    discard(spareName)
  }

  /** Ends the servers that were started for a [spawn] which never came. */
  fun discardUnused() {
    discardEarly()
    discardSuccessor()
  }

  // ── Snapshots and servers ───────────────────────────────────────────

  /**
   * The snapshot for [plan]. [isBeside]: whether whoever asks could end another server, and wants
   * to hear of it when there is no room beside that one. [onLayers] is as of a [Builder].
   */
  fun snapshot(
      plan: Plan,
      isBeside: Boolean,
      onLayers: (leftOut: List<Path>) -> Unit = {},
      onProgress: (BuildProgress) -> Unit,
  ): BaseSnapshot {
    snapshotOfEarly(plan)?.let {
      return it
    }
    discardUnused()
    val builder =
        Builder(
            spareName,
            isBeside,
            limits.capacityMs,
            limits.readyMs,
            limits.connectMs,
            installMs = limits.deployMs,
            onLoaded = loaded::add,
            isForChange = hasServed,
            makeWay = { warmer.makeWayFor(it, onProgress) },
            onLayers = onLayers,
        )
    val recipe = plan.serverRecipe()
    val prepared = warmer.onceThereIsRoom {
      reconnecting {
        snapshots.prepare(it, recipe, plan.metadata, plan.selection, builder, onProgress)
      }
    }
    successor = prepared.successor
    val base = prepared.base
    loaded += base.snapshot.id
    // Every build makes one, natively. Without the session's own state in it, it is the recipe's
    // with the plugin, which somebody else may have built.
    val isOurs = plan.isSnapshotOwn || plan.isNative && !base.snapshot.cached
    if (isOurs) disposable += base.snapshot.id
    return base
  }

  /**
   * Which plugins would wait for their data with [plan] if the project's were as [metadata] says,
   * or null where nobody can tell from here.
   */
  fun split(plan: Plan, metadata: ProjectMetadata): PluginSplit? =
      try {
        snapshots.split(plan.recipe, metadata, plan.selection)
      } catch (_: LocalInputException) {
        null // It is for the next server to say what is wrong with a file.
      }

  /** Propel did not restore a server from [base] after all. The next [snapshot] is another. */
  fun forget(base: BaseSnapshot) = snapshots.markUnusable(base)

  /** Whether another server from [base] can be given all that it needs. */
  fun canRepeat(base: BaseSnapshot) = snapshots.isComplete(base)

  /** Starts a server for [plan] from [base], in place of any other that this project has. */
  fun spawn(base: BaseSnapshot, plan: Plan): DevServer =
      (adoptEarly() ?: adoptSuccessor(base) ?: restore(base, plan)).also {
        hasServed = true
        (loaded - base.snapshot.id).forEach(client::coolSnapshot)
        loaded.clear()
        loaded += base.snapshot.id
      }

  private fun restore(base: BaseSnapshot, plan: Plan): DevServer = reconnecting {
    warmer.cancel()
    ports.leadNowhere()
    // Their room goes to this one, and so does that of their snapshot.
    names.forEach(it::killInstance)
    val id = base.snapshot.id
    worthKeeping = id.takeUnless { plan.isSnapshotOwn }
    dispose(except = id)
    val instance = warmer.onceThereIsRoom { isDue ->
      spawn(it, base, plan, capacityMs = if (isDue) 0 else limits.capacityMs)
    }
    try {
      if (!plan.isNative) attach(instance, plan.hasCompanion)
      else {
        // The plugin was already there when the snapshot was taken, so it has said something.
        val end = base.snapshot.stats.snapshotLogOffset.takeUnless { ui.verbose } ?: 0
        attach(instance, plan.hasCompanion, plan.metadata, end)
      }
    } catch (e: IOException) {
      e.rethrowInterrupt()
      killAll() // It runs, and nobody can use it.
      throw e
    }
  }

  /** The call alone, after which nobody but Propel knows of the server. */
  private fun spawn(client: PropelClient, base: BaseSnapshot, plan: Plan, capacityMs: Long) =
      client.spawnInstance(
          SpawnRequest(
              snapshot = base.snapshot.id,
              name = name,
              metadata = if (plan.hasCompanion) ServerMetadata.of(token, base.devWorld) else null,
              timeoutMs = limits.readyMs,
              waitCapacityMs = capacityMs,
              // One whose start was broken off may hold the name for another moment.
              replace = true,
          )
      )

  /**
   * Removes the snapshots that only a server from them needed, which must be gone. Never fails:
   * Propel prunes what stays behind once it has expired, and the next call tries again.
   */
  fun dispose(except: String? = null) {
    for (id in disposable - setOfNotNull(except)) {
      try {
        client.removeSnapshot(id)
        disposable -= id
        loaded -= id
      } catch (e: PropelException) {
        if (reported.add(id)) {
          ui.warning("Could not remove a snapshot that is no longer needed: ${e.message}")
        }
      }
    }
  }

  /**
   * All that the server [id] has logged from its first start on, so also before its snapshot was
   * taken. Nothing where Propel does not tell: it is only asked for to explain something.
   */
  fun logOf(id: String): List<String> {
    val lines = Collections.synchronizedList(mutableListOf<String>())
    try {
      client.streamLogs(id, follow = false, from = 0) { lines += it.text }.use { it.join(LOG_MS) }
    } catch (e: IOException) {
      e.rethrowInterrupt()
    }
    return lines.toList()
  }

  /**
   * Puts a fresh server in the place of [server], to which its players are handed over. Says it
   * when some of them could not be.
   */
  fun reset(server: DevServer): DevServer {
    server.close()
    val fresh = client.resetInstance(server.id, limits.readyMs)
    fresh.cutOff?.let { ui.status(it.message) }
    return attach(fresh, withCompanion = true)
  }

  private fun attach(
      instance: Instance,
      withCompanion: Boolean,
      plugin: ProjectMetadata? = null,
      startEnd: Long = 0,
  ): DevServer {
    ports.check(instance)
    val game =
        instance.forwarded(PropelTomlRules.GAME_PORT)
            ?: throw ServerStartException("Propel does not forward the game port")
    val log = ServerLog({ client }, instance.id, ui, plugin, startEnd)
    var attached = false
    try {
      val companion = if (withCompanion) connectTo(instance, log) else null
      if (companion == null) log.pluginRuns(true)
      attached = true
      ports.leadTo(instance, game, withCompanion)
      return DevServer(instance.id, game, log, companion)
    } finally {
      if (!attached) log.close()
    }
  }

  private fun connectTo(
      instance: Instance,
      log: ServerLog,
      timeoutMs: Long = limits.connectMs,
  ): CompanionClient {
    val address =
        instance.forwarded(RecipeSynthesizer.COMPANION_PORT)
            ?: throw ServerStartException("Propel does not forward the companion's port")
    val endpoint = CompanionEndpoint(address.host, address.port, token)
    // Until there is a connection, the end of the log is all that tells of the server's. From then
    // on the connection does, and the log may break off for reasons of its own.
    val connecting = AtomicBoolean(true)
    val companion = CompanionClient({ endpoint }, isAlive = { !connecting.get() || log.isRunning })
    val problem =
        when (val outcome = companion.connect(timeoutMs)) {
          is ConnectOutcome.Incompatible -> outcome.message
          ConnectOutcome.Died -> "The server stopped while it was starting"
          ConnectOutcome.TimedOut -> "The Propel Dev companion does not answer"
          ConnectOutcome.Connected -> {
            connecting.set(false)
            if (companion.awaitServerReady(timeoutMs)) return companion
            "The server did not finish starting"
          }
        }
    companion.close()
    throw ServerStartException(problem)
  }

  /**
   * Whether [server] is still there, for when it has stopped [seeming][DevServer.seemsUp] so. Lost
   * connections to one that is are made again, for which the companion gets [timeoutMs].
   */
  fun recover(server: DevServer, timeoutMs: Long = limits.connectMs): Boolean =
      try {
        val instance = look(server.id)
        if (instance?.isUp != true) false
        else {
          if (!server.log.isRunning) reopen(server.log)
          if (server.companion?.isConnected == false) {
            server.reconnected(connectTo(instance, server.log, timeoutMs))
          }
          true
        }
      } catch (e: IOException) {
        e.rethrowInterrupt()
        false // One that cannot be reached is no use.
      }

  /**
   * Asks a few times, as nothing is lost as long as the server is there. Never wakes Propel:
   * servers do not survive their daemon.
   */
  private fun look(id: String): Instance? {
    repeat(LOOKS - 1) {
      try {
        return client.getInstance(id)
      } catch (_: PropelUnreachableException) {
        Thread.sleep(LOOK_PAUSE_MS)
      }
    }
    return client.getInstance(id)
  }

  /** The server can do without somebody who reads its log. The next look tries again. */
  private fun reopen(log: ServerLog) {
    try {
      log.reopen()
    } catch (e: IOException) {
      e.rethrowInterrupt()
    }
  }

  /**
   * Ends [server], and whatever else goes by this project's names, but for the one that is about to
   * take its place. Never fails, but says so when a server may still be there.
   */
  fun kill(server: DevServer) {
    end(server, if (successor == null) names else listOf(name))
  }

  /**
   * Ends [server], if there is one, and whatever else goes by this project's names. Never fails,
   * but says so when a server may still be there, and then returns false.
   */
  fun killAll(server: DevServer? = null): Boolean {
    successor = null
    return end(server, names)
  }

  private fun end(server: DevServer?, others: List<String>): Boolean {
    ports.leadNowhere()
    server?.close()
    early?.cancel() // Or it would still come after this.
    early = null
    // By its id first: from then on, Propel refuses to finish a reset of it. One that does not go
    // is no reason to leave another one there.
    val problems = (listOfNotNull(server?.id) + others).mapNotNull(::problemOfEnding)
    problems.firstOrNull()?.let(::sayItStays)
    return problems.isEmpty()
  }

  private fun problemOfEnding(server: String): PropelException? =
      try {
        client.killInstance(server)
        null
      } catch (e: PropelException) {
        e
      }

  /** One that is gone already is no error, so something else is wrong. */
  private fun sayItStays(e: PropelException) = ui.warning("Could not stop the server: ${e.message}")

  /**
   * Runs [call], and once more when the daemon has gone to sleep, is going down, has been replaced
   * or refuses the token: `connect` knows where it is now, and with which token.
   */
  private fun <T> reconnecting(call: (PropelClient) -> T): T =
      try {
        call(client)
      } catch (e: PropelException) {
        if (
            e !is PropelUnreachableException && (e as? PropelApiException)?.callsForConnect != true
        ) {
          throw e
        }
        client.close()
        client = connect()
        call(client)
      }

  /** Comes after [killAll]. */
  override fun close() {
    ports.close()
    dispose(except = worthKeeping)
    client.close()
  }

  companion object {
    private const val HASH_CHARS = 12
    /** Propel takes 63 characters in all, with a "-next" at the end. */
    private const val TITLE_CHARS = 40
    private val NO_NAME = Regex("[^a-z0-9._-]+")
    private const val LOOKS = 3
    private const val LOOK_PAUSE_MS = 200L
    private const val LOG_MS = 5_000L

    /**
     * What the first server of a session in [projectDir] goes by: the digits make it the only one,
     * and the directory's name is for people. `propel` knows the servers of one session by what is
     * up to there (`src/servers.rs` of `propelmc/propel`).
     */
    fun nameOf(projectDir: File): String {
      val untitled = untitledNameOf(projectDir)
      val directory = projectDir.canonicalFile.name
      val title = directory.lowercase().replace(NO_NAME, "-").take(TITLE_CHARS).trim('-')
      return if (title.isEmpty()) untitled else "$untitled-$title"
    }

    /** The same without the title, which is what older versions called their servers. */
    private fun untitledNameOf(projectDir: File) =
        "dev-${Blob.of(projectDir.canonicalPath.toByteArray()).sha256.take(HASH_CHARS)}"
  }
}
