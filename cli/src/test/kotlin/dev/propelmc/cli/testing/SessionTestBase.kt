package dev.propelmc.cli.testing

import dev.propelmc.cli.commands.DevOptions
import dev.propelmc.cli.config.PropelToml
import dev.propelmc.cli.config.PropelTomlReader
import dev.propelmc.cli.config.RequestedMode
import dev.propelmc.cli.config.SnapshotTuning
import dev.propelmc.cli.gradle.ProjectMetadata
import dev.propelmc.cli.propel.PropelClient
import dev.propelmc.cli.server.DevCache
import dev.propelmc.cli.server.EmbeddedJars
import dev.propelmc.cli.session.BackgroundLayerWarmer
import dev.propelmc.cli.session.PropelDevSession
import dev.propelmc.cli.session.SessionLimits
import dev.propelmc.cli.session.SessionRecord
import dev.propelmc.cli.session.SessionServices
import dev.propelmc.cli.ui.InteractivePrompts
import dev.propelmc.cli.ui.RecordingTerminal
import dev.propelmc.cli.ui.TerminalUI
import java.io.File
import java.nio.file.Path
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import org.jline.utils.NonBlockingReader
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.io.TempDir

/**
 * Runs whole sessions in a project of their own, against a [FakePropelHost] and a Gradle that has
 * compiled whatever the test says. Everything in between is the real thing: the files, the watcher,
 * the connections.
 */
internal abstract class SessionTestBase {

  @TempDir lateinit var temp: File

  /** In place of the user's own, which no test may touch. */
  @TempDir lateinit var cacheDir: Path
  protected val project: File by lazy { temp.canonicalFile }
  protected val host = FakePropelHost()

  /** Has every line that was drawn, also the ones that others took the place of. */
  protected val screen = RecordingTerminal()
  protected val ui = TerminalUI(screen)
  protected lateinit var gradle: FakeGradleBridge
  protected val shop by lazy {
    shopMetadata(
        listOf(file("build/classes/java/main")),
        runtimeClasspath = listOf(file("libs/money-1.0.jar")),
    )
  }

  /** The last session's. One that has ended may still be reading from its own. */
  private var keyboard = Keyboard()
  private val sessions = mutableListOf<Running>()

  protected open val limits =
      SessionLimits(
          connectMs = 2_000,
          readyMs = 2_000,
          capacityMs = 0,
          deployMs = 2_000,
          saveMs = 2_000,
          finalSaveMs = 1_000,
          shutdownMs = 10_000,
          watchMs = 50,
      )

  protected open val embedded: EmbeddedJars
    get() = testJars

  protected open val tuning = SnapshotTuning()

  /** For anything that a test waits for. */
  protected open val patienceMs = 10_000L

  /** A session on its thread. */
  protected class Running(val session: PropelDevSession) {
    @Volatile
    var failure: Throwable? = null
      private set

    val thread =
        Thread(
                {
                  try {
                    session.run()
                  } catch (
                      @Suppress("TooGenericExceptionCaught") // For the test to look at.
                      e: Throwable) {
                    failure = e
                  }
                },
                "session-under-test",
            )
            .apply { start() }

    fun stop() {
      session.stop() // Waits for the end, for as long as its limits say.
      thread.join(STOP_MS)
      assertFalse(thread.isAlive, "the session ends")
    }
  }

  @BeforeEach
  fun setUpProject() {
    write("propel.toml", RECIPE)
    compile(body = 1)
    write("src/main/java/Shop.java", "1")
    gradle = FakeGradleBridge(project, ui, nextMetadata = shop)
  }

  @AfterEach
  fun endSessions() {
    host.buildGate.countDown()
    host.lookGate.countDown()
    host.spawnAnswerGate.countDown()
    host.resetAnswerGate.countDown()
    host.checkpointAnswerGate.countDown()
    sessions.forEach { it.stop() }
    host.close()
  }

  // ── The project ─────────────────────────────────────────────────────

  protected fun file(path: String) = File(project, path)

  protected fun write(path: String, text: String): File =
      file(path).apply { writeAtOnce(text.toByteArray()) }

  /** What a save does: Gradle has new output, and the watcher a changed file. */
  protected fun save(body: Int, vararg methods: String) {
    compile(body, *methods)
    write("src/main/java/Shop.java", "$body ${methods.toList()}")
  }

  /** Makes Gradle's next output. Another [body] can be patched, another set of methods cannot. */
  protected fun compile(body: Int, vararg methods: String) {
    val all = listOf("tick") + methods
    BytecodeFixtures.writeClassFile(
        file("build/classes/java/main"),
        shop.mainClass,
        BytecodeFixtures.generateClass(
            name = shop.mainClass.replace('.', '/'),
            methods =
                all.map {
                  BytecodeFixtures.MethodSpec(it, body = BytecodeFixtures.bodyReturning(body))
                },
        ),
    )
  }

  /** Leaves what Gradle writes about a build, which an early server goes by. */
  protected fun leaveBuildOf(metadata: ProjectMetadata) = leaveBuild(project, metadata)

  // ── The server ──────────────────────────────────────────────────────

  /** Does something on the server that runs now, as somebody in the game or the plugin would. */
  protected fun serverWith(path: String, text: String) =
      checkNotNull(host.live?.companion).change(path, text)

  protected fun serverHas(): Map<String, String> = checkNotNull(host.live?.companion).contents()

  // ── The session ─────────────────────────────────────────────────────

  protected fun begin(
      mode: RequestedMode = RequestedMode.AUTO,
      freshWorld: Boolean = false,
      instant: Boolean = true,
      port: Int? = null,
      isTty: Boolean = true,
      parallelStart: Boolean = true,
      layered: Boolean = true,
      refreshBase: Boolean = false,
      /** Off, as most tests are about what comes of both layers, whatever is made of them first. */
      smartCold: Boolean = false,
      debounceMs: Long = 0,
      eula: Boolean = false,
      inBackground: Boolean = false,
      recipe: PropelToml? = PropelTomlReader.readProject(project),
      propel: () -> PropelClient = host::client,
  ): Running {
    val options =
        DevOptions(
            projectDir = project,
            recipe = recipe,
            mode = mode,
            freshWorld = freshWorld,
            instant = instant,
            port = port,
            debounceMs = debounceMs,
            eula = eula,
            parallelStart = parallelStart,
            layered = layered,
            refreshBase = refreshBase,
            smartCold = smartCold,
            inBackground = inBackground,
        )
    keyboard = Keyboard()
    val cache = DevCache(cacheDir)
    val services = SessionServices(gradle, { propel() }, embedded, limits, cache, tuning)
    val prompts = InteractivePrompts(RecordingTerminal(isTty, scriptedReader = keyboard))
    lateinit var session: PropelDevSession
    session = PropelDevSession(options, ui, prompts, services) { session.stop() }
    return Running(session).also { sessions += it }
  }

  /** The last session that began. */
  protected fun running(): Running = sessions.last()

  /** Starts a session and waits until it watches. */
  protected fun beginAndWatch(
      mode: RequestedMode = RequestedMode.AUTO,
      freshWorld: Boolean = false,
      instant: Boolean = true,
      port: Int? = null,
      layered: Boolean = true,
  ): Running = round(WATCHING) { begin(mode, freshWorld, instant, port, layered = layered) }

  protected fun press(key: Char) {
    keyboard.typed += key.code
    keyboard.typed += '\n'.code
  }

  /** Does something and waits until the session is done with it, and [ends] as it should. */
  protected fun <T> round(ends: String, act: () -> T): T {
    awaitLastRound()
    val before = screen.writes.size
    val toldBefore = timesToldReady()
    val result = act()
    awaiting("a round that ends with \"$ends\"") {
      screen.writes.drop(before).any { WATCHING in it || WAITING in it }
    }
    val last = screen.writes.drop(before).first { WATCHING in it || WAITING in it }
    assertTrue(ends in last, "ended with \"$last\":\n${screen.raw}")
    // What the server is told last gets there on its own time.
    if (ends == WATCHING && host.live?.companion != null) {
      awaiting("last word to the server") { timesToldReady() > toldBefore }
    }
    return result
  }

  /** The session says to whoever asks it that a round is over, and only then on the screen. */
  private fun awaitLastRound() {
    if (sessions.lastOrNull()?.thread?.isAlive != true) return
    awaiting("end of the last round on the screen") {
      val isOver = SessionRecord.read(project)?.working == false
      !isOver || screen.writes.last().let { WATCHING in it || WAITING in it }
    }
  }

  private fun timesToldReady() = host.events.count { it == "status ready" }

  /** Forgets the events so far, does something, and returns the events of the round it starts. */
  protected fun eventsOf(ends: String = WATCHING, act: () -> Unit): List<String> {
    host.events.clear()
    round(ends, act)
    return host.events.toList()
  }

  protected fun awaiting(what: String, condition: () -> Boolean) {
    val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(patienceMs)
    while (!condition()) {
      check(System.nanoTime() < deadline) { "no $what:\n${host.events}\n${screen.raw}" }
      Thread.sleep(5)
    }
  }

  protected fun warmers() =
      Thread.getAllStackTraces().keys.filter { it.name == BackgroundLayerWarmer.THREAD }

  /** The files of the state that the server has. */
  protected fun stateOf() = serverHas().keys.filterNot { it.startsWith("build/") }.toSet()

  /** It may be said a moment after somebody was told that the round is over. */
  protected fun assertSaid(text: String) =
      awaiting("\"$text\" on the screen") { screen.writes.any { text in it } }

  protected fun assertNotSaid(text: String) =
      assertFalse(screen.writes.any { text in it }, "\"$text\" is in:\n${screen.raw}")

  protected fun timesSaid(text: String) = screen.raw.split(text).size - 1

  /** Blocks as a terminal does, and never ends. */
  private class Keyboard : NonBlockingReader() {
    val typed = LinkedBlockingQueue<Int>()

    override fun read(timeout: Long, isPeek: Boolean): Int =
        typed.poll(timeout, TimeUnit.MILLISECONDS) ?: READ_EXPIRED

    override fun readBuffered(b: CharArray?, off: Int, len: Int, timeout: Long): Int =
        throw UnsupportedOperationException("a session reads one key at a time")

    override fun close() {
      // Nothing to let go of.
    }
  }

  protected companion object {
    private const val STOP_MS = 5_000L
    const val WATCHING = "Watching for changes"
    const val WAITING = "Waiting for changes"

    const val RECIPE = "[server]\ntype = \"paper@26.3\"\neula = true\n"
  }
}
