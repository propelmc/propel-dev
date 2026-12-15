package dev.propelmc.cli.session

import dev.propelmc.cli.commands.DevOptions
import dev.propelmc.cli.gradle.GradleBridge
import dev.propelmc.cli.propel.PropelClient
import dev.propelmc.cli.propel.PropelConnection
import dev.propelmc.cli.server.EmbeddedJars
import dev.propelmc.cli.ui.InteractivePrompts
import dev.propelmc.cli.ui.TerminalUI
import dev.propelmc.cli.watch.FileWatcher
import dev.propelmc.cli.watch.WatchRoots
import java.io.File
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

  private val events = LinkedBlockingQueue<Event>()
  private val recipe = ProjectRecipe(options.projectDir, options.recipe)

  private val finished = CountDownLatch(1)
  private val lock = Any()
  private var worker: Thread? = null
  private var stopping = false

  /** Everything to let go of at the end, the last one first. */
  private val opened = ArrayDeque<AutoCloseable>()

  /**
   * Runs until [stop] is called, usually by Ctrl-C. Throws a [SessionFailedException] when there is
   * nothing to run.
   */
  fun run() {
    synchronized(lock) {
      if (stopping) return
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
   * Ends the session from another thread, and waits until the world is saved and the server gone,
   * within reason. Calling it again changes nothing.
   */
  fun stop() {
    synchronized(lock) {
      stopping = true
      worker?.interrupt()
      worker = null
    }
    // Only then, or the session would take the build for a failed one.
    services.gradle.cancel()
    finished.await(services.limits.shutdownMs, TimeUnit.MILLISECONDS)
  }

  private fun finish() {
    try {
      ui.clearPinnedFooter()
      while (true) {
        val next = opened.removeLastOrNull() ?: break
        try {
          next.close()
        } catch (e: IOException) {
          ui.warning("Could not end everything: ${e.message}")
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
    val relay = openRelay()
    val host = connect(relay).closedAtTheEnd()
    val build = ProjectBuild(options.projectDir, services.gradle)
    val loop =
        ReloadLoop(
            options,
            ui,
            Planner(ui, options.mode, recipe, build),
            host,
            services.limits,
        )
    watchFiles()
    readKeys()
    // Before anything else goes, the world is saved and the server ended.
    AutoCloseable(loop::close).closedAtTheEnd()
    try {
      ui.phase { loop.start().also { hint() } }
    } catch (_: NotAPropelProjectException) {
      throw SessionFailedException(
          "This project does not apply the dev.propelmc Gradle plugin",
          listOf(
              "Add it to an existing project with 'propel dev init'",
              "Or start a new one with 'propel create'",
          ),
      )
    }
    while (true) turn(loop)
  }

  /** Waits for something to happen, and deals with all of it at once. */
  private fun turn(loop: ReloadLoop) {
    val first = events.poll(services.limits.watchMs, TimeUnit.MILLISECONDS)
    if (first == null) {
      if (!loop.isServerWell()) ui.phase { loop.reportCrash() }
      return
    }
    val batch = mutableListOf(first).also { events.drainTo(it) }
    val paths = batch.filterIsInstance<Event.Saved>().flatMap { it.paths }.toSet()
    val keys = batch.filterIsInstance<Event.Pressed>().map { it.key }.toSet()
    val ofServer = recipe.concerns(paths)
    val ofPlugin = paths.filterNot(recipe::isServerFile)
    if (keys.isEmpty() && !ofServer && ofPlugin.isEmpty()) return

    val changes = Changes(paths, ofServer, force = Key.SWAP in keys)
    ui.phase {
      if (ofServer || ofPlugin.isNotEmpty()) change("Change detected: ${shown(paths)}")
      when {
        Key.RESET_WORLD in keys -> {
          change("Starting the world over")
          loop.resetWorld(changes)
        }
        else -> {
          if (changes.force) change("Reloading on a fresh server")
          loop.reload(changes)
        }
      }
    }
  }

  private fun shown(paths: Set<String>): String {
    val project = FileWatcher.normalizePath(options.projectDir.absoluteFile.normalize().path)
    val first = File(paths.first()).relativeToOrSelf(File(project)).invariantSeparatorsPath
    return if (paths.size == 1) first else "$first (+${paths.size - 1} more)"
  }

  // ── What a session needs ────────────────────────────────────────────

  /** Two sessions would each put their own world in the place of the other's. */
  private fun openLock() {
    val held =
        SessionLock.take(options.projectDir)
            ?: throw SessionFailedException(
                "Another 'propel dev' is running in this project",
                listOf("Stop it first: both would write the same dev world"),
            )
    held.closedAtTheEnd()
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
            services.embedded,
            relay,
            open,
        )
      }
    } catch (e: IOException) {
      if (Thread.interrupted()) throw InterruptedException().initCause(e)
      throw SessionFailedException(
          e.message ?: "Propel does not answer",
          listOf("'propel doctor' says what is wrong"),
          e,
      )
    }
  }

  private fun watchFiles() {
    val watcher =
        FileWatcher(
            roots = { WatchRoots.of(options.projectDir, recipe.declared) },
            debounceMs = options.debounceMs,
            onChange = { events += Event.Saved(it) },
        )
    watcher.start()
    AutoCloseable(watcher::stop).closedAtTheEnd()
  }

  private fun readKeys() {
    if (!prompts.isInteractive) return
    prompts.hideTyping().closedAtTheEnd()
    KeyReader(prompts::readTyped) { events += Event.Pressed(it) }.closedAtTheEnd()
  }

  private fun hint() {
    if (prompts.isInteractive) {
      ui.status("s + Enter: fresh server   r + Enter: new world   Ctrl-C: stop")
    }
  }
}
