package dev.propelmc.cli.session

import dev.propelmc.cli.commands.DevOptions
import dev.propelmc.cli.commands.failureOf
import dev.propelmc.cli.config.SnapshotTuning
import dev.propelmc.cli.gradle.GradleBridge
import dev.propelmc.cli.propel.PropelClient
import dev.propelmc.cli.propel.PropelConnection
import dev.propelmc.cli.server.BaseSnapshots
import dev.propelmc.cli.server.DevCache
import dev.propelmc.cli.server.EmbeddedJars
import dev.propelmc.cli.server.LayerPolicy
import dev.propelmc.cli.ui.InteractivePrompts
import dev.propelmc.cli.ui.TerminalUI
import dev.propelmc.cli.util.rethrowInterrupt
import dev.propelmc.cli.watch.FileWatcher
import dev.propelmc.cli.watch.WatchRoots
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** A session that cannot begin. [hints] say what to do about it. */
internal class SessionFailedException(
    message: String,
    val hints: List<String> = emptyList(),
    cause: Exception? = null,
) : Exception(message, cause)

/** What a session talks to. The tests have other ones. */
internal class SessionServices(
    val gradle: GradleBridge,
    /** Finds the daemon and wakes it. The argument hears what Propel says meanwhile. */
    val propel: ((String) -> Unit) -> PropelClient = PropelConnection()::open,
    val embedded: EmbeddedJars = EmbeddedJars.load(),
    val limits: SessionLimits = SessionLimits(),
    val cache: DevCache = DevCache.ofThisUser(),
    val tuning: SnapshotTuning = SnapshotTuning.ofThisMachine(),
)

/**
 * `propel dev` from its start to Ctrl-C. It collects what happens (saves, keys, a server that is
 * gone) and has the [ReloadLoop] deal with it, one round after the other, all on the thread that
 * called [run].
 */
internal class PropelDevSession(
    private val options: DevOptions,
    private val ui: TerminalUI,
    private val prompts: InteractivePrompts,
    private val services: SessionServices,
) {
  private sealed interface Event {
    class Saved(val paths: List<String>) : Event

    class Pressed(val key: Key) : Event
  }

  /**
   * What has yet to be dealt with. Whoever adds to it or finds it empty says so in the [record].
   */
  private val events = LinkedBlockingQueue<Event>()
  private val recipe = ProjectRecipe(options.projectDir, options.recipe)

  private val watcher =
      FileWatcher(
          roots = {
            val gradle = services.gradle
            WatchRoots.of(
                options.projectDir,
                recipe.declared,
                gradle.siblings,
                gradle.localLibraries,
            )
          },
          debounceMs = options.debounceMs,
          onChange = { happened(Event.Saved(it)) },
      )

  private val finished = CountDownLatch(1)
  private val lock = Any()
  private var worker: Thread? = null
  private var stopping = false
  @Volatile private var host: ServerHost? = null

  /** Whether all that happened in the world is here, or nothing did. */
  @Volatile private var isWorldSaved = true

  /** Null until the project is this session's. Written to by whoever holds the lock of [events]. */
  private var record: SessionRecord.Keeper? = null

  /** What the last round has come to. */
  private var latest = WORKING

  /** Everything to let go of at the end, the last one first. */
  private val opened = ArrayDeque<AutoCloseable>()

  /**
   * Runs until [stop] is called, usually by Ctrl-C. Throws a [SessionFailedException] when there is
   * nothing to run.
   */
  fun run() {
    synchronized(lock) {
      if (stopping) {
        finished.countDown()
        return
      }
      worker = Thread.currentThread()
    }
    try {
      work()
    } catch (e: InterruptedException) {
      if (!synchronized(lock) { stopping }) throw e
    } finally {
      // From here on nobody may break off what saves the world.
      synchronized(lock) { worker = null }
      Thread.interrupted()
      finish()
    }
  }

  /**
   * Ends the session from another thread, and waits until the world is saved and the server gone.
   * When that takes too long, the server goes without a word: nobody is left to use it, and it
   * would hold its memory until the next session. False then, and when the world could not be
   * saved.
   *
   * Calling it again changes nothing, and has the same answer without another wait.
   */
  fun stop(): Boolean = isStoppedWell

  private val isStoppedWell by lazy(::end)

  private fun end(): Boolean {
    synchronized(lock) {
      stopping = true
      worker?.interrupt()
      worker = null
    }
    // Only then, or the session would take the build for a failed one.
    services.gradle.cancel()
    if (finished.await(services.limits.shutdownMs, TimeUnit.MILLISECONDS)) return isWorldSaved
    val kill = Thread({ host?.killAll() }, "session-last-kill").apply { isDaemon = true }
    kill.start()
    kill.join(services.limits.lastKillMs)
    return false
  }

  private fun finish() {
    try {
      ui.clearPinnedFooter()
      sayWorking() // The server is about to go, so nobody is to turn to it any more.
      while (true) {
        val next = opened.removeLastOrNull() ?: break
        try {
          next.close()
        } catch (
            @Suppress("TooGenericExceptionCaught") // Whatever it is, the server must still go.
            e: Exception) {
          ui.warning("Could not end everything: ${e.message ?: e.javaClass.simpleName}")
        }
      }
    } finally {
      // The program is on its way out, and may be gone once nobody waits for this any more.
      if (synchronized(lock) { stopping }) ui.endView()
      finished.countDown()
    }
  }

  private fun <T : AutoCloseable> T.closedAtTheEnd(): T = also { opened += it }

  private fun work() {
    services.gradle.closedAtTheEnd()
    openLock()
    val requests = openRecord()
    val relay = openRelay()
    // From here on, as to connect can take as long as Propel takes to wake up.
    watcher.start()
    AutoCloseable(watcher::stop).closedAtTheEnd()
    requests.start()
    val host = connect(relay).closedAtTheEnd()
    this.host = host
    val build = ProjectBuild(options.projectDir, services.gradle)
    val loop = ReloadLoop(options, ui, recipe, build, host, services.limits)
    readKeys()
    // Before anything else goes, the world is saved and the server ended.
    AutoCloseable {
          isWorldSaved = false
          isWorldSaved = loop.close()
        }
        .closedAtTheEnd()
    round(loop) { loop.start().also { hint(loop.dependencies) } }
    while (true) turn(loop)
  }

  /** One round of [loop], which whoever wants something of the server waits for. */
  private fun round(loop: ReloadLoop, body: TerminalUI.() -> TerminalUI.PhaseEnd) {
    ui.phase {
      sayWorking()
      body().also {
        latest = SessionRecord(false, loop.playable, loop.codeFrom, loop.problem)
        sayDone()
      }
    }
  }

  private fun sayWorking() = synchronized(events) { record?.write(WORKING) }

  /** Nothing is left to do, unless something has happened meanwhile. */
  private fun sayDone() = synchronized(events) { if (events.isEmpty()) record?.write(latest) }

  /** From any thread. Once this returns, nobody takes the server for what was last saved. */
  private fun happened(event: Event) =
      synchronized(events) {
        events += event
        record?.write(WORKING)
      }

  /** Waits for something to happen, and deals with all of it at once. */
  private fun turn(loop: ReloadLoop) {
    val first = events.poll(services.limits.watchMs, TimeUnit.MILLISECONDS)
    if (first == null) {
      if (loop.isServerWell()) loop.useQuietTime() else round(loop) { loop.reportCrash() }
      return
    }
    val batch = mutableListOf(first).also { events.drainTo(it) }
    val paths = batch.filterIsInstance<Event.Saved>().flatMap { it.paths }.toSet()
    val keys = batch.filterIsInstance<Event.Pressed>().map { it.key }.toSet()
    val sorted = recipe.sort(paths)
    val news = sorted.news
    if (keys.isEmpty() && news.isEmpty()) return sayDone()

    val changes = Changes(news, sorted.changesServer, force = Key.SWAP in keys)
    round(loop) {
      if (news.isNotEmpty()) change("Change detected: ${shownPaths(options.projectDir, news)}")
      when {
        Key.RESET_WORLD in keys -> {
          change("Starting the world over")
          loop.startOver(StartOver.EVERYTHING, changes)
        }
        Key.RESET_DEPENDENCIES in keys -> {
          change("New data for the plugins that start with yours")
          loop.startOver(StartOver.DEPENDENCIES, changes)
        }
        else -> {
          if (changes.force) change("Reloading on a fresh server")
          loop.reload(changes)
        }
      }
    }
  }

  // ── What a session needs ────────────────────────────────────────────

  /** Two sessions would each put their own world in the place of the other's. */
  private fun openLock() {
    val held =
        try {
          SessionLock.take(options.projectDir)
        } catch (e: IOException) {
          throw SessionFailedException("Cannot write to .propel: ${e.message}", cause = e)
        }
            ?: throw SessionFailedException(
                "Another 'propel dev' is running in this project",
                listOf("Stop it first: both would write the same dev world"),
            )
    held.closedAtTheEnd()
  }

  /** Tells `propel dev exec` of this session, and how to have it look for changes. */
  private fun openRecord(): LookRequests {
    val requests =
        try {
          LookRequests {
            watcher.lookNow()
            record?.isTrue == true
          }
        } catch (e: IOException) {
          throw SessionFailedException("No port can be opened here: ${e.message}", cause = e)
        }
    record = SessionRecord.Keeper(options.projectDir, ui, requests.port).closedAtTheEnd()
    sayWorking()
    // Before the record goes, as what a request finds is written there.
    return requests.closedAtTheEnd()
  }

  private fun openRelay(): PortRelay? {
    val port = options.port ?: return null
    try {
      return PortRelay(port).closedAtTheEnd()
    } catch (e: IOException) {
      throw SessionFailedException("Port $port cannot be used: ${e.message}", cause = e)
    }
  }

  private fun connect(relay: PortRelay?): ServerHost {
    val open = { services.propel(ui::spinSubstatus) }
    try {
      return ui.spin("Connecting to Propel...") {
        ServerHost(
            options.projectDir,
            ui,
            services.limits,
            BaseSnapshots(
                options.projectDir.toPath(),
                services.embedded,
                if (options.refreshBase) services.cache.withoutSnapshots() else services.cache,
                services.tuning,
                layerPolicy(),
            ),
            ServerPorts(relay),
            open,
        )
      }
    } catch (e: IOException) {
      e.rethrowInterrupt()
      val failure = failureOf(e)
      throw SessionFailedException(failure.headline, failure.hints, e)
    }
  }

  private fun layerPolicy(): LayerPolicy =
      when {
        !options.layered -> LayerPolicy.NEVER
        // Who asks for new snapshots waits for them.
        options.smartCold && !options.refreshBase -> LayerPolicy.ON_WARM
        else -> LayerPolicy.ALWAYS
      }

  private fun readKeys() {
    if (!prompts.isInteractive) return
    prompts.hideTyping().closedAtTheEnd()
    KeyReader(prompts::readTyped) { happened(Event.Pressed(it)) }.closedAtTheEnd()
  }

  private fun hint(dependencies: List<String>) {
    if (!prompts.isInteractive) return
    val (swap, reset) = Key.SWAP.howTo to Key.RESET_WORLD.howTo
    ui.status("$swap: fresh server   $reset: new world and data   Ctrl-C: stop")
    if (dependencies.isEmpty()) return
    val whose =
        dependencies.singleOrNull() ?: "the ${dependencies.size} plugins that start with yours"
    ui.status("${Key.RESET_DEPENDENCIES.howTo}: new data for $whose")
  }

  private companion object {
    val WORKING = SessionRecord(working = true)
  }
}
