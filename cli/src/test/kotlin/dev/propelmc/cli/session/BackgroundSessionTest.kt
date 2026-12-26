package dev.propelmc.cli.session

import dev.propelmc.cli.commands.CommandFailed
import dev.propelmc.cli.commands.Detach
import dev.propelmc.cli.testing.BrokenSession
import dev.propelmc.cli.testing.BusySession
import dev.propelmc.cli.testing.LostSession
import dev.propelmc.cli.testing.PseudoTerminal
import dev.propelmc.cli.testing.RecordQuestion
import dev.propelmc.cli.testing.SessionOfItsOwn
import dev.propelmc.cli.testing.SessionOfItsOwn.Thing
import dev.propelmc.cli.testing.StartOfASession
import dev.propelmc.cli.testing.TerminalQuestion
import dev.propelmc.cli.testing.cleanedUpAfter
import dev.propelmc.cli.testing.commandOf
import dev.propelmc.cli.testing.startMain
import dev.propelmc.cli.util.Platform
import dev.propelmc.cli.util.TimeLimit
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.condition.DisabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir

/** Sessions in programs of their own, and whoever starts one. */
@Timeout(60)
internal class BackgroundSessionTest {
  @TempDir lateinit var temp: File
  @TempDir lateinit var cache: Path
  private val project by lazy { temp.canonicalFile }
  private val said = mutableListOf<String>()

  @AfterEach
  fun endSession() {
    SessionRecord.read(project)?.pid?.let(ProcessHandle::of)?.ifPresent { it.destroyForcibly() }
  }

  private fun command(thing: Thing) = commandOf(SessionOfItsOwn, "$project", "$cache", "$thing")

  private fun start(command: List<String>) = BackgroundSession(project, command, said::add).start()

  private fun process(session: SessionRecord?) = ProcessHandle.of(checkNotNull(session?.pid)).get()

  @Test
  fun `it goes on when the one that started it is through`() {
    val killed = """{"working":false,"server":"ins_0","pid":1}"""
    File(project, ".propel").mkdirs()
    File(project, ".propel/session.json").writeText(killed)
    val session = start(command(Thing.GO_WELL)).session
    assertNull(session?.trouble)
    assertTrue(said.any { "Server started" in it }, "$said")
    assertTrue(said.any { "No keys here" in it }, "all that it said until then: $said")
    assertTrue(process(session).isAlive)
    assertEquals(session, RunningSession(project).now())

    assertNull(RunningSession(project).stop().lostWorld)
    process(session).onExit().get(PATIENCE_S, TimeUnit.SECONDS)
  }

  /** One in a container has the process id of the last one there. */
  @Test
  fun `what a killed one has said is not taken for its own`() {
    File(project, ".propel").mkdirs()
    val record = File(project, ".propel/session.json")
    record.writeText("""{"working":false,"server":"ins_0","pid":28}""")
    assertEquals(0, start(commandOf(RecordQuestion, "$project")).exitCode)
    assertEquals("false", said.single())
    // Nor for that of one whose world is saved: somebody may be waiting to see it.
    assertEquals(0, record.length())
    assertTrue(record.exists())
  }

  @Test
  fun `where nothing can be written there it says so, and starts nothing`() {
    File(project, ".propel/session.json/in-the-way").mkdirs()
    val failure =
        assertThrows(CommandFailed::class.java) { start(commandOf(RecordQuestion, "$project")) }
    assertTrue("Cannot write to .propel: " in failure.message, failure.message)
    assertEquals(emptyList<String>(), said)
  }

  @Test
  fun `where another one has begun meanwhile it starts nothing`() {
    SessionLock.take(project).use {
      val start = start(commandOf(RecordQuestion, "$project"))
      assertEquals(Detach.RUNS_ALREADY, start.exitCode)
    }
    assertEquals(emptyList<String>(), said)
  }

  /** As when somebody else ends it and its world cannot be saved. */
  @Test
  fun `one at rest with nothing that runs is not ready`() {
    val start = start(commandOf(LostSession, "$project"))
    assertNull(start.session)
    assertEquals(3, start.exitCode)
  }

  /** Nobody has seen it in the moment when it was ready, as with a starter that was suspended. */
  @Test
  fun `one that goes on with a save that does not build is not waited for`() {
    val session = start(commandOf(BrokenSession, "$project")).session
    assertEquals("build_failed", session?.trouble?.code)
    assertTrue(process(session).isAlive)
  }

  @Test
  fun `one whose first build fails is ended again, and has said why`() {
    val start = start(command(Thing.BUILD_FAILS))
    assertNull(start.session, "it never was ready, for nobody")
    assertEquals(12, start.exitCode)
    assertTrue(said.any { "Build failed" in it }, "$said")
    assertTrue(said.none { "No keys here" in it }, "$said")
    val error = said.last { it.isNotEmpty() }
    assertTrue("build_failed" in error && "Nothing runs in the background now" in error, error)
    assertFalse(SessionLock.isHeld(project))
  }

  @Test
  fun `when the time is over it goes on by itself`() {
    val limit = TimeLimit(1)
    val start = BackgroundSession(project, command(Thing.GO_WELL), said::add).start(limit)
    assertEquals(true, start.session?.working)
    assertTrue(limit.isOver)
    val session = RunningSession(project).ready()
    assertTrue(process(session).isAlive)
    assertEquals(session.pid, SessionRecord.read(project)?.pid)
  }

  @Test
  fun `when the time is over it says what the session is at`() {
    val busy = BackgroundSession(project, commandOf(BusySession, "$project"), said::add)
    assertEquals(BusySession.DOING, busy.start(TimeLimit(1)).session?.doing)
  }

  @Test
  fun `one that fails when nobody waits any more is ended, and its reason is there`() {
    val late = BackgroundSession(project, command(Thing.BUILD_FAILS), said::add).start(TimeLimit(1))
    assertEquals(true, late.session?.working)
    val session = SessionRecord.read(project)
    ProcessHandle.of(checkNotNull(session?.pid)).ifPresent {
      it.onExit().get(PATIENCE_S, TimeUnit.SECONDS)
    }
    assertFalse(SessionLock.isHeld(project))
    val failure =
        assertThrows(NoServerException::class.java) { RunningSession(project).now() }.problem
    assertEquals("build_failed", failure.code)
    assertEquals(
        "The last 'propel dev --detach' did not get ready: The last build failed",
        failure.message,
    )
  }

  @Test
  fun `of two at once one starts the session, and both have the same answer`() {
    val session = command(Thing.GO_WELL).toTypedArray()
    val starters = List(2) { startMain(StartOfASession, "$project", *session) }
    val answers = starters.map { it.inputStream.bufferedReader().readText() }
    for (starter in starters) {
      assertTrue(starter.waitFor(PATIENCE_S, TimeUnit.SECONDS))
      assertEquals(0, starter.exitValue())
    }
    val pid = RunningSession(project).ready().pid
    for (answer in answers) {
      assertTrue("\"state\":\"ready\"" in answer && "\"pid\":$pid," in answer, "$answers")
    }
    assertEquals(1, answers.count { "\"started\":true}" in it }, "$answers")
    assertEquals(1, answers.count { "\"started\":false}" in it }, "$answers")
  }

  @Test
  @DisabledOnOs(OS.WINDOWS, disabledReason = "it has no such signal")
  fun `Ctrl-C ends no session that another one has started`() {
    val session = command(Thing.TAKE_FOREVER).toTypedArray()
    val first = startMain(StartOfASession, "$project", *session)
    val lines = first.errorStream.bufferedReader()
    while (true) if ("Build succeeded" in (lines.readLine() ?: error("it ended"))) break

    val second = startMain(StartOfASession, "$project", *session)
    assertFalse(second.waitFor(1, TimeUnit.SECONDS), "it waits for the first one's")
    ProcessBuilder("kill", "-INT", "${second.pid()}").start().waitFor()
    assertTrue(second.waitFor(PATIENCE_S, TimeUnit.SECONDS))
    assertEquals(130, second.exitValue())
    assertTrue(SessionLock.isHeld(project))
    assertTrue(first.isAlive)
    first.toHandle().destroy()
    assertTrue(first.waitFor(PATIENCE_S, TimeUnit.SECONDS))
    assertFalse(SessionLock.isHeld(project))
  }

  /** Nothing in the program that is killed has a chance to take its request back. */
  @Test
  @DisabledOnOs(OS.WINDOWS, disabledReason = "it has no such signals")
  fun `what was asked of a suspended one is over with whoever has asked`() {
    val pid = checkNotNull(start(command(Thing.GO_WELL)).session?.pid)
    fun signal(name: String, to: Long) = ProcessBuilder("kill", "-$name", "$to").start().waitFor()
    fun requests() =
        File(project, ".propel").list().orEmpty().filter { SessionRequest.of(it) != null }
    signal("STOP", pid)
    val ask = cleanedUpAfter(BackgroundSession.commandFor(listOf("reload", "--fresh-world")))
    val client = ProcessBuilder(ask).directory(project).start()
    while (requests().isEmpty()) {
      assertTrue(client.isAlive, "it waits for an answer")
      Thread.sleep(20)
    }
    client.toHandle().destroyForcibly()
    assertTrue(client.waitFor(PATIENCE_S, TimeUnit.SECONDS))
    assertEquals(1, requests().size)
    signal("CONT", pid)
    val session = RunningSession(project).ready()
    assertEquals(emptyList<String>(), requests())
    assertNull(session.kept)
    val log = File(project, ".propel/session.log").readText()
    assertFalse("Starting the world over" in log, log)
  }

  @Test
  fun `one that ends by itself has its own exit code`() {
    File(project, "propel.toml").writeText("[server]\ntype = \"paper@26.3\"\neula = true\n")
    File(project, "build.gradle.kts").createNewFile()
    val nowhere = listOf("--detached", "--host", "http://127.0.0.1:2")
    val start = start(cleanedUpAfter(BackgroundSession.commandFor(nowhere)))
    assertNull(start.session)
    assertEquals(13, start.exitCode, "$said")
    assertTrue(said.any { "✗" in it && "127.0.0.1:2" in it }, "$said")
  }

  @Test
  @DisabledOnOs(OS.WINDOWS, disabledReason = "it has no such signal")
  fun `Ctrl-C before it is ready ends both`() {
    val session = command(Thing.TAKE_FOREVER).toTypedArray()
    val starter = startMain(StartOfASession, "$project", *session)
    val lines = starter.errorStream.bufferedReader()
    while (true) if ("Build succeeded" in (lines.readLine() ?: error("it ended"))) break
    val pid = checkNotNull(SessionRecord.read(project)?.pid)
    ProcessBuilder("kill", "-INT", "${starter.pid()}").start().waitFor()
    assertTrue(starter.waitFor(PATIENCE_S, TimeUnit.SECONDS))
    assertEquals(130, starter.exitValue())
    assertTrue(lines.readLines().none { "Exception" in it }, "it hears it out")
    assertFalse(SessionLock.isHeld(project))
    assertFalse(ProcessHandle.of(pid).isPresent)
  }

  /** `kill 0` and closing the terminal reach the whole group of processes. */
  @Test
  @DisabledOnOs(OS.WINDOWS, disabledReason = "it has no groups of processes")
  fun `it is in a group of its own, by setsid or by Perl`() {
    for (tool in listOf("setsid", "perl")) {
      val found = Platform.onPath(System.getenv("PATH"), tool).firstOrNull(Files::isExecutable)
      if (found == null) continue // macOS has no setsid.
      val path = Files.createDirectories(cache.resolve(tool))
      Files.createSymbolicLink(path.resolve(tool), found)
      val command = BackgroundSession.commandFor(listOf("--detached"), "$path")
      val detaches = command.takeWhile { !it.endsWith("java") }
      assertTrue(tool in detaches.first(), "$command")
      val words = listOf("sh", "-c", "echo $$; ps -o pgid= -p $$; echo \"$1\"", "x", "a  'b'")
      val program = ProcessBuilder(detaches + words).start()
      val (pid, group, last) = program.inputStream.bufferedReader().readLines()
      assertEquals("${program.pid()}", pid, "it is not started by another one")
      assertEquals(pid, group.trim())
      assertEquals("a  'b'", last)
    }
    val neither = BackgroundSession.commandFor(listOf("--detached"), "$project")
    assertTrue(neither.first().endsWith("java"), "$neither")
  }

  @Test
  fun `it runs this program, with the same Java`() {
    val command = BackgroundSession.commandFor(listOf("--detached", "--port", "25570"), "")
    val java = ProcessHandle.current().info().command().orElse(null)
    assumeTrue(java != null)
    assertNotNull(command.find { File(it).parent == File(java).parent }, "$command")
    val classPath = command[command.indexOf("-cp") + 1]
    assertEquals(System.getProperty("java.class.path"), classPath)
    val own = listOf("dev.propelmc.cli.PropelDevKt", "--detached", "--port", "25570")
    assertEquals(own, command.takeLast(4))
    Class.forName(own.first()).getMethod("main", Array<String>::class.java)
  }

  /** Or it would unpack JLine's library, and leave it behind when it is killed. */
  @Test
  @DisabledOnOs(OS.WINDOWS, disabledReason = "a test cannot open a terminal there")
  fun `it does not even look for a terminal`() {
    val own = BackgroundSession.commandFor(emptyList(), path = "")
    val command = cleanedUpAfter(own.dropLast(1) + TerminalQuestion.javaClass.name)
    PseudoTerminal().use { terminal ->
      val asked =
          ProcessBuilder(command).redirectInput(terminal.file).redirectError(terminal.file).start()
      assertEquals("false", asked.inputStream.bufferedReader().readText().trim())
    }
  }

  private companion object {
    const val PATIENCE_S = 30L
  }
}
