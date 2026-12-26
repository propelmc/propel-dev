package dev.propelmc.cli.session

import dev.propelmc.cli.commands.CommandFailed
import dev.propelmc.cli.commands.Detach
import dev.propelmc.cli.commands.DevOptions
import dev.propelmc.cli.commands.INTERNAL
import dev.propelmc.cli.commands.commandFailed
import dev.propelmc.cli.config.SnapshotTuning
import dev.propelmc.cli.gradle.GradleBridge
import dev.propelmc.cli.propel.PropelApiException
import dev.propelmc.cli.propel.PropelClient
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

/** What a session talks to. The tests have other ones. */
internal class SessionServices(
    val gradle: GradleBridge,
    /** Finds the daemon and wakes it. The argument hears what Propel says meanwhile. */
    val propel: ((String) -> Unit) -> PropelClient,
    val embedded: EmbeddedJars = EmbeddedJars.load(),
    val limits: SessionLimits = SessionLimits(),
    val cache: DevCache = DevCache.ofThisUser(),
    val tuning: SnapshotTuning = SnapshotTuning.ofThisUser(),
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
    /** Ends the program, for whoever asks for it from elsewhere ([SessionRequest.STOP]). */
    private val endProgram: () -> Unit,
) {
  private sealed interface Event {
    class Saved(val paths: List<String>) : Event

    /** A key, or the same by a [request] from elsewhere. */
    class Pressed(val key: Key, val request: SessionRequest.Taken? = null) : Event {
      fun isWanted() = request?.isWanted ?: true
    }
  }

  /**
   * What has yet to be dealt with. Whoever adds to it or finds it empty says so in the [record].
   */
  private val events = LinkedBlockingQueue<Event>()

  /** What is being dealt with of it, until the session is at rest. */
  private val taken = mutableListOf<SessionRequest.Taken>()
  private val recipe = ProjectRecipe(options.projectDir, options.recipe, options.eula)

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
  @Volatile private var isAskedToEnd = false
  @Volatile private var host: ServerHost? = null

  /** Why not all that happened in the world is here. Null when it is, or when nothing did. */
  @Volatile private var lostWorld: RoundProblem? = null

  /**
   * Whether it waits for the next save when a round comes to nothing. One in the background only
   * does once it was ready: until then it ends, and whoever has started it is told why.
   */
  private var goesOn = !options.inBackground

  /** Why it ended before that, for those who ask later ([SessionRecord.startProblem]). */
  private var startProblem: RoundProblem? = null

  /** What takes a while just now, for the [record]. */
  private var doing: String? = null

  /** Null until the project is this session's. Written to by whoever holds the lock of [events]. */
  private var record: SessionRecord.Keeper? = null

  /** What the last round has come to. */
  private var latest = SessionRecord()

  /** Everything to let go of at the end, the last one first. */
  private val opened = ArrayDeque<AutoCloseable>()

  /**
   * Runs until [stop] is called, usually by Ctrl-C. Throws a [CommandFailed] when there is nothing
   * to run.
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
    } catch (e: CommandFailed) {
      val isEnded = goesOn || synchronized(lock) { stopping } // Nobody asks what became of those.
      val problem = startProblem ?: RoundProblem(e.code, e.message, e.lines + e.hints)
      startProblem = problem.takeUnless { isEnded }
      throw e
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
    if (finished.await(services.limits.shutdownMs, TimeUnit.MILLISECONDS)) return lostWorld == null
    val kill = Thread({ host?.killAll() }, "session-last-kill").apply { isDaemon = true }
    kill.start()
    kill.join(services.limits.lastKillMs)
    return false
  }

  private fun finish() {
    try {
      ui.clearPinnedFooter()
      if (isAskedToEnd) ui.block { change("Ended by 'propel dev stop'") }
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
    SessionIndex(services.cache.sessions).add(options.projectDir).closedAtTheEnd()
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
          lostWorld = RoundProblem.WORLD_LOST
          val isSaved = loop.close()
          lostWorld =
              if (isSaved) null
              else loop.problem?.takeIf { it.isAboutTheWorld } ?: RoundProblem.WORLD_LOST
        }
        .closedAtTheEnd()
    round(loop) {
      loop.start().also { if (goesOn || loop.record().trouble == null) nameKeys(loop) }
    }
    while (true) turn(loop)
  }

  /** One round of [loop], which whoever wants something of the server waits for. */
  private fun round(loop: ReloadLoop, body: TerminalUI.() -> TerminalUI.PhaseEnd) {
    ui.phase {
      sayWorking()
      body().also {
        latest = loop.record()
        latest.trouble
            ?.takeUnless { goesOn }
            ?.let {
              val gone = loop.states.settle().startedOver.called?.let(SessionRecord::saidOfNew)
              val problem = it.copy(lines = it.lines + listOfNotNull(gone))
              startProblem = problem
              throw Detach.failed(problem)
            }
        // "Ready" is for all that was saved until then, and what the watcher finds a moment later
        // is still part of the start.
        if (!goesOn) watcher.lookNow()
        sayDone(loop)
      }
    }
  }

  private fun sayWorking(step: String? = null) =
      synchronized(events) {
        doing = step
        record?.write(SessionRecord(working = true, doing = step))
      }

  /**
   * Nothing is left to do, unless something has happened meanwhile. Whoever has asked for something
   * is answered with this, so nothing is deleted for them any more.
   */
  private fun sayDone(loop: ReloadLoop) {
    val kept =
        synchronized(events) {
          if (events.isNotEmpty()) return
          val outcome = loop.states.settle()
          val gone = outcome.startedOver.called.takeIf { latest.trouble != null }
          latest =
              latest.copy(
                  kept = outcome.kept.called ?: latest.kept,
                  startedOver = gone ?: latest.startedOver,
              )
          record?.write(latest)
          requireRecord()
          goesOn = true
          outcome.kept
        }
    taken.forEach(AutoCloseable::close)
    taken.clear()
    sayKept(kept)
  }

  private fun sayKept(kept: StartOver) {
    val key = Key.entries.find { it.startsOver == kept && it != Key.SWAP } ?: return
    ui.status(
        if (latest.trouble == null) "The ${kept.called} was kept, as nobody waited any more"
        else
            "The ${kept.called} was kept. ${key.howToAnywhere} starts it over once this is put right"
    )
  }

  /** Whoever waits for one in the background to be ready would not hear of it. */
  private fun requireRecord() {
    val failure = record?.failure?.takeUnless { goesOn } ?: return
    val problem = "Cannot write to .propel: ${failure.message}"
    throw CommandFailed(INTERNAL, problem, listOf(NoServerException.START_AGAIN)).because(failure)
  }

  /** From any thread. Once this returns, nobody takes the server for what was last saved. */
  private fun happened(event: Event) =
      synchronized(events) {
        events += event
        sayWorking(doing)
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
    val pressed = batch.filterIsInstance<Event.Pressed>()
    taken += pressed.mapNotNull { it.request }
    val sorted = recipe.sort(paths)
    val news = sorted.news
    if (pressed.isEmpty() && news.isEmpty()) return sayDone(loop)

    for (one in pressed) loop.states.startOverWithout(one.key.startsOver, one::isWanted)
    round(loop) {
      if (news.isNotEmpty()) change("Change detected: ${shownPaths(options.projectDir, news)}")
      when (pressed.maxOfOrNull { it.key.startsOver }) {
        StartOver.EVERYTHING -> change("Starting the world over")
        StartOver.DEPENDENCIES -> change("New data for the plugins that start with yours")
        StartOver.NOTHING -> change("Reloading on a fresh server")
        null -> Unit
      }
      loop.reload(Changes(news, sorted.changesServer, force = pressed.isNotEmpty()))
    }
  }

  // ── What a session needs ────────────────────────────────────────────

  /** Two sessions would each put their own world in the place of the other's. */
  private fun openLock() {
    val project = options.projectDir
    try {
      val held = SessionLock.take(project) ?: throw AlreadyRuns(project)
      held.closedAtTheEnd()
      ui.copyTo(SessionLog(project)::add)
    } catch (e: IOException) {
      throw CommandFailed(INTERNAL, "Cannot write to .propel: ${e.message}").because(e)
    }
  }

  /** Tells other commands of this session, and how to have it look for changes. */
  private fun openRecord(): LookRequests {
    val requests =
        try {
          LookRequests(::look)
        } catch (e: IOException) {
          throw CommandFailed(INTERNAL, "No port can be opened here: ${e.message}").because(e)
        }
    val startedWith = SessionOptions.of(options)
    val keeper = SessionRecord.Keeper(options.projectDir, ui, requests.port, startedWith)
    record = keeper
    // What is left behind is for `propel dev stop`, and for whoever asks what became of the start.
    AutoCloseable {
          if (startProblem == null && lostWorld == null) keeper.close()
          else keeper.write(SessionRecord(problem = lostWorld, startProblem = startProblem))
        }
        .closedAtTheEnd()
    sayWorking()
    requireRecord()
    ui.onStep = ::sayWorking
    AutoCloseable { ui.onStep = {} }.closedAtTheEnd()
    // Before the record goes, as what a request finds is written there.
    return requests.closedAtTheEnd()
  }

  /** For another command, which hears nothing if the record is not to be trusted. */
  private fun look(): Boolean {
    watcher.lookNow()
    for (one in SessionRequest.takeAll(options.projectDir)) {
      val key = one.request.key
      if (key != null) happened(Event.Pressed(key, one))
      else if (!isAskedToEnd) {
        isAskedToEnd = true
        Thread(endProgram, "session-stop-asked").apply { isDaemon = true }.start()
      }
    }
    return record?.isTrue == true
  }

  /**
   * For the port that players are to join on. Another checkout of the project has the same
   * `propel.toml`, so what only that says must not keep one of two sessions from starting.
   */
  private fun openRelay(): PortRelay? {
    val port = options.port ?: options.recipe?.dev?.port?.toInt() ?: return null
    try {
      return PortRelay(port).closedAtTheEnd().also {
        synchronized(events) { record?.startedWith("--port", "$port") }
        sayWorking()
      }
    } catch (e: IOException) {
      val problem = "Port $port cannot be used: ${e.message}"
      if (options.port == null) {
        ui.warning("$problem. Propel picks another one")
        return null
      }
      throw CommandFailed(
              PropelApiException.IN_USE,
              problem,
              listOf("Choose another one with --port"),
          )
          .because(e)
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
      throw commandFailed(e, ui.verbose)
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

  private fun nameKeys(loop: ReloadLoop) {
    if (!prompts.isInteractive) {
      ui.hint("No keys here: 'propel dev reload' takes a fresh server, 'propel dev stop' ends all")
      ui.hint("'propel dev reload --fresh-world' starts the world and all data over")
      return
    }
    val (swap, reset) = Key.SWAP.howTo to Key.RESET_WORLD.howTo
    ui.hint("$swap: fresh server   $reset: new world and data   Ctrl-C: stop")
    val dependencies = loop.dependencies
    if (dependencies.isEmpty()) return
    val whose =
        dependencies.singleOrNull() ?: "the ${dependencies.size} plugins that start with yours"
    ui.hint("${Key.RESET_DEPENDENCIES.howTo}: new data for $whose")
  }
}
