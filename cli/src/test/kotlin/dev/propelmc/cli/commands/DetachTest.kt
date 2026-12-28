package dev.propelmc.cli.commands

import com.github.ajalt.clikt.testing.CliktCommandTestResult
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.propelmc.cli.session.BackgroundSession
import dev.propelmc.cli.session.LookRequests
import dev.propelmc.cli.session.RoundProblem
import dev.propelmc.cli.session.SessionLock
import dev.propelmc.cli.session.SessionRecord
import dev.propelmc.cli.testing.RenderTestBase
import dev.propelmc.cli.ui.RecordingTerminal
import dev.propelmc.cli.ui.assertEmittedInOrder
import dev.propelmc.cli.ui.assertViewClosed
import dev.propelmc.cli.util.TimeLimit
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout

/** What `propel dev --detach` says. `BackgroundSessionTest` has the programs themselves. */
@Timeout(60)
class DetachTest : RenderTestBase() {

  private lateinit var terminal: RecordingTerminal
  private val sessions = mutableListOf<DevOptions>()

  private var lock: SessionLock? = null
  private val requests = LookRequests { true }.apply { start() }

  @AfterEach
  fun endSession() {
    requests.close()
    lock?.close()
  }

  /** Has a session run here that was started with [options]. */
  private fun session(record: SessionRecord, options: Map<String, String>? = null) {
    lock = lock ?: checkNotNull(SessionLock.take(canonicalTempDir))
    SessionRecord.Keeper(canonicalTempDir, newUi().first, requests.port, options).write(record)
  }

  /** The arguments that sessions in the background were started with. */
  private val started = mutableListOf<List<String>>()

  /** What the next one says, does and comes to. */
  private var asItStarts: () -> Unit = {}
  private var says = listOf<String>()
  private var start = BackgroundSession.Start(SessionRecord(server = "ins_1", address = ADDRESS), 0)
  private var limit = TimeLimit()

  @BeforeEach
  fun aProject() {
    write("build.gradle.kts", "")
    write("propel.toml", RECIPE)
  }

  private fun run(vararg args: String, isTty: Boolean = false): CliktCommandTestResult {
    val (ui, screen) = newUi(isTty = isTty)
    terminal = screen
    val background: StartInBackground = { directory, arguments, limit, show ->
      assertEquals(canonicalTempDir, directory)
      started += arguments
      this.limit = limit
      says.forEach(show)
      asItStarts()
      start
    }
    return DevCommand(
            ui,
            newPrompts(screen),
            environmentOf(),
            startInBackground = background,
        ) {
          sessions += it
        }
        .result(*args)
  }

  private fun messageOf(result: CliktCommandTestResult) = errorOf(result).get("message").asString

  private fun errorOf(result: CliktCommandTestResult): JsonObject =
      JsonParser.parseString(result.stderr).asJsonObject.getAsJsonObject("error")

  @Test
  fun `it shows what the session says until it is ready, and prints where to join`() {
    says = listOf("", "  ✓  Build succeeded 2s", "", "", "  ✓  Server started 1s", "")
    assertEquals(0, run("--detach", "--port", "25565", "-v").statusCode)
    assertEquals(listOf(listOf("--detached", "--port", "25565", "-v")), started)
    assertEquals(emptyList<DevOptions>(), sessions, "this program is no session")
    assertEquals(listOf(ADDRESS), terminal.data)
    terminal.assertEmittedInOrder(
        "Propel Dev",
        "Build succeeded 2s",
        "Server started 1s",
        "Started. It goes on in the background until 'propel dev stop'",
        "'propel dev logs -f' shows what it says",
    )
    assertNull(limit.ms)
    val text = terminal.writes.joinToString("\n") { it.trimEnd() }
    assertTrue(
        "Build succeeded 2s\n\n  ✓  Server started 1s\n\n  ✓  Started. It goes on" in text,
        text,
    )
    assertFalse("\n\n\n" in text, text)
    terminal.assertViewClosed()
  }

  @Test
  fun `quietly it shows only warnings, but all of it when it comes to nothing`() {
    says =
        listOf(
            "  ✓  Build succeeded 2s",
            "[12:00:00 INFO]: Hello",
            "  ⚠  Not running: Maps",
            "  What to do about it",
            "  ➜  Join:  $ADDRESS",
            "  total 3s",
        )
    assertEquals(0, run("--detach", "-q").statusCode)
    val said = terminal.writes.joinToString("\n")
    assertTrue("Not running: Maps" in said, said)
    assertTrue("What to do about it" in said, said)
    for (it in listOf("Hello", "Build succeeded", "Join:", "total")) assertFalse(it in said, said)
    assertEquals(listOf(ADDRESS), terminal.data)

    says = listOf("[12:00:00 ERROR]: no", "  ✗  Shop did not load")
    start = BackgroundSession.Start(null, 12)
    assertEquals(12, run("--detach", "-q").statusCode)
    terminal.assertEmittedInOrder("[12:00:00 ERROR]: no", "Shop did not load")
  }

  @Test
  fun `for a program it is the line of status, and that it was started`() {
    says = listOf("  ✓  Build succeeded 2s")
    val result = run("--detach", "--json")
    assertEquals(0, result.statusCode)
    assertEquals(
        """{"state":"ready","server":"ins_1","address":"$ADDRESS","started":true}""",
        terminal.data.single(),
    )
    assertEquals(emptyList<String>(), terminal.writes)
    assertEquals("", result.stderr)
  }

  @Test
  fun `one whose first round came to nothing says what a program needs to know`() {
    val broken = RoundProblem("build_failed", "The last build failed", listOf("A.java:3: no"))
    val failure = Detach.failed(broken)
    assertEquals("The last build failed", failure.message)
    assertEquals(
        """{"code":"build_failed","message":"The last build failed","retryable":false,""" +
            """"details":{"lines":["A.java:3: no"]},"hint":"${failure.hints.single()}"}""",
        failure.toJson().removeSurrounding("{\"error\":", "}"),
    )
  }

  @Test
  fun `one that ends by itself has said why, and its exit code is this one's`() {
    start = BackgroundSession.Start(null, 13)
    says = listOf("  ✗  The runtime cannot be reached")
    assertEquals(13, run("--detach").statusCode)
    val problems = terminal.writes.filter { "✗" in it }
    assertEquals(1, problems.size, "$problems")

    says = listOf("""{"error":{"code":"daemon_unreachable","message":"no"}}""")
    val failed = run("--detach", "--json")
    assertEquals(13, failed.statusCode)
    assertEquals("daemon_unreachable", errorOf(failed).get("code").asString)
  }

  @Test
  fun `one that was ended, or could not even start`() {
    start = BackgroundSession.Start(null, 0)
    assertEquals(130, run("--detach").statusCode)
    terminal.assertEmittedInOrder("It was ended before it was ready")
    assertEquals("cancelled", errorOf(run("--detach", "--json")).get("code").asString)
    // It says itself that its world could not be saved.
    start = BackgroundSession.Start(null, ExitCodes.CANCELLED)
    assertEquals("cancelled", errorOf(run("--detach", "--json")).get("code").asString)

    start = BackgroundSession.Start(null, 1)
    says = listOf("Error: no such Java")
    assertEquals("internal", errorOf(run("--detach", "--json")).get("code").asString)
  }

  /** A signal leaves it no time to say anything, such as when the memory runs out. */
  @Test
  fun `one that was killed is said to be`() {
    start = BackgroundSession.Start(null, 137)
    assertEquals(1, run("--detach").statusCode)
    terminal.assertEmittedInOrder("The session was killed before it was ready")
    says = listOf("  ✓  Build succeeded 2s")
    val error = errorOf(run("--detach", "--json"))
    assertEquals("The session was killed before it was ready", error.get("message").asString)
    assertTrue("Build succeeded" in "${error.get("details")}", "$error")
  }

  @Test
  fun `what has to be asked or refused is so before anything starts`() {
    write("propel.toml", RECIPE.replace("true", "false"))
    assertEquals(14, run("--detach").statusCode)
    file("propel.toml").delete()
    val unasked = run("--detach", "--json", isTty = true)
    assertEquals(14, unasked.statusCode, "a program gets no question")
    assertTrue("--eula" in errorOf(unasked).get("hint").asString, unasked.stderr)
    file("build.gradle.kts").delete()
    assertEquals(14, run("--detach").statusCode)
    assertEquals(emptyList<List<String>>(), started)
  }

  @Test
  fun `--timeout ends the wait and not the session, which it has started`() {
    start = BackgroundSession.Start(SessionRecord(working = true, doing = "Preparing"), 0)
    assertEquals(10, run("--detach", "--timeout", "90s").statusCode)
    assertEquals(90_000L, limit.ms)
    assertEquals(listOf("--detached", "--timeout", "90s"), started.single())
    terminal.assertEmittedInOrder(
        "Still working after 1m30s: Preparing",
        "It goes on. 'propel dev status --wait' waits for it again",
    )
    assertEquals(emptyList<String>(), terminal.data)
    val error = errorOf(run("--detach", "--timeout=2", "--json"))
    assertEquals("timeout", error.get("code").asString)
    assertEquals(
        """{"state":"working","doing":"Preparing","started":true}""",
        "${error.get("details")}",
    )
    // The session gets the same arguments, and is no reader of this one.
    assertEquals(0, run("--detached", "--timeout", "90s").statusCode)
    assertEquals(1, sessions.size)
  }

  @Test
  fun `one that goes on with a save that does not build fails as it would for status`() {
    val broken = RoundProblem("build_failed", "The last build failed", listOf("A.java:3: no"))
    val session = SessionRecord(server = "ins_1", problem = broken)
    start = BackgroundSession.Start(session.copy(codeFrom = System.currentTimeMillis()), 0)
    assertEquals(12, run("--detach").statusCode)
    terminal.assertEmittedInOrder("The last build failed", "A.java:3: no", "The server still runs")
    val error = errorOf(run("--detach", "--json"))
    assertEquals("""{"lines":["A.java:3: no"],"started":true}""", "${error.get("details")}")
  }

  @Test
  fun `--timeout is for --detach alone`() {
    assertEquals(14, run("--timeout", "90s").statusCode)
    terminal.assertEmittedInOrder("--timeout only goes with --detach")
    assertEquals(emptyList<DevOptions>(), sessions)
  }

  @Test
  fun `why the last one never was ready is said before the next one starts`() {
    session(SessionRecord(startProblem = RoundProblem("build_failed", "The last build failed")))
    lock?.close()
    assertEquals(0, run("--detach").statusCode)
    terminal.assertEmittedInOrder(
        "The last one did not get ready: The last build failed",
        "Started",
    )
    assertEquals(1, started.size)
  }

  // ── Beside one that runs ────────────────────────────────────────────

  @Test
  fun `where one runs already, that is the answer, and none is started`() {
    session(ready)
    file("propel.toml").delete() // What a new one needs is not asked for.
    assertEquals(0, run("--detach").statusCode)
    assertEquals(listOf(ADDRESS), terminal.data)
    terminal.assertEmittedInOrder(
        "'propel dev' runs here already, so nothing was started",
        "'propel dev logs -f' shows what it says",
    )
    assertFalse("propel dev stop" in terminal.raw, "it may be somebody else's")
    terminal.assertViewClosed()

    assertEquals(0, run("--detach", "--json").statusCode)
    val answer = terminal.data.single()
    assertEquals(emptyList<String>(), terminal.writes)
    val (ui, screen) = newUi(isTty = false)
    DevCommand(ui, newPrompts(screen), environmentOf()) {}.result("status", "--json")
    assertEquals(screen.data.single().dropLast(1) + ""","started":false}""", answer)
    assertEquals(emptyList<List<String>>(), started)
  }

  @Test
  fun `it waits for one that is still working, and one that has failed fails`() {
    session(SessionRecord(working = true))
    val answer = CompletableFuture.supplyAsync { run("--detach").statusCode }
    Thread.sleep(200)
    assertFalse(answer.isDone)
    val broken = RoundProblem("build_failed", "The last build failed", listOf("A.java:3: no"))
    session(ready.copy(problem = broken, codeFrom = System.currentTimeMillis()))
    assertEquals(12, answer.get(10, TimeUnit.SECONDS))
    terminal.assertEmittedInOrder("The last build failed", "A.java:3: no", "The server still runs")
    val failed = run("--detach", "--json")
    assertEquals(12, failed.statusCode)
    assertEquals("build_failed", errorOf(failed).get("code").asString)
    assertEquals(
        """{"lines":["A.java:3: no"],"started":false}""",
        "${errorOf(failed).get("details")}",
    )
    assertEquals(emptyList<List<String>>(), started)
  }

  @Test
  fun `--timeout ends the wait for one that somebody else has started, too`() {
    session(SessionRecord(working = true, doing = "Preparing"))
    assertEquals(10, run("--detach", "--timeout", "200ms").statusCode)
    terminal.assertEmittedInOrder("Still working after 200ms: Preparing")
    val details =
        errorOf(run("--detach", "--timeout", "200ms", "--json")).getAsJsonObject("details")
    assertEquals("working", details.get("state").asString)
    assertFalse(details.get("started").asBoolean)
    assertEquals(emptyList<List<String>>(), started)
  }

  @Test
  fun `one that fails while somebody waits for it is not started once more`() {
    session(SessionRecord(working = true))
    val answer = CompletableFuture.supplyAsync { run("--detach", "--json") }
    Thread.sleep(200)
    session(SessionRecord(startProblem = RoundProblem("build_failed", "no", listOf("A.java:3"))))
    lock?.close()
    val failed = answer.get(10, TimeUnit.SECONDS)
    assertEquals(12, failed.statusCode)
    assertEquals("The last 'propel dev --detach' did not get ready: no", messageOf(failed))
    assertEquals(emptyList<List<String>>(), started)
  }

  @Test
  fun `one that ends while somebody waits for it makes way for another`() {
    session(SessionRecord(working = true))
    val answer = CompletableFuture.supplyAsync { run("--detach").statusCode }
    Thread.sleep(200)
    lock?.close()
    assertEquals(0, answer.get(10, TimeUnit.SECONDS))
    assertEquals(1, started.size)
  }

  @Test
  fun `where another one was faster, that one is the answer`() {
    start = BackgroundSession.Start(null, Detach.RUNS_ALREADY)
    asItStarts = { session(ready) }
    assertEquals(0, run("--detach").statusCode)
    assertEquals(listOf(ADDRESS), terminal.data)
    assertEquals(1, started.size)
  }

  @Test
  fun `an option that it was not started with is refused by name`() {
    val options = mapOf("--port" to "25565", "--mode" to "auto", "--debounce" to "300ms")
    session(ready, options)
    val others =
        listOf(
            listOf("--port", "25580") to "--port 25580",
            listOf("--port=25580") to "--port 25580",
            listOf("--mode", "native") to "--mode native",
            listOf("--debounce", "1s") to "--debounce 1s",
            listOf("--no-instant") to "--no-instant",
            listOf("--no-layers") to "--no-layers",
            listOf("--refresh") to "--refresh",
            listOf("--port", "25565", "--no-layers", "--fresh-world") to
                "--no-layers, --fresh-world",
        )
    for ((typed, named) in others) {
      assertEquals(13, run("--detach", *typed.toTypedArray()).statusCode, named)
      terminal.assertEmittedInOrder("but not with $named", "'propel dev stop' if it is yours")
    }
    assertEquals(13, run("--detach", "--fresh-world").statusCode)
    terminal.assertEmittedInOrder("not with --fresh-world", "'propel dev reload --fresh-world'")
    val failed = run("--detach", "--no-instant", "--json")
    assertEquals("in_use", errorOf(failed).get("code").asString)

    // The same again is no other one.
    assertEquals(0, run("--detach", "--port", "25565", "--debounce=300ms", "--eula").statusCode)
    session(ready.copy(working = true), options + ("--fresh-world" to ""))
    asItStarts = { error("none is to be started") }
    val answer = CompletableFuture.supplyAsync { run("--detach", "--fresh-world").statusCode }
    Thread.sleep(200)
    assertFalse(answer.isDone, "it is just being started with that")
    session(ready, options)
    assertEquals(0, answer.get(10, TimeUnit.SECONDS))
  }

  @Test
  fun `one that does not answer is no session that is ready`() {
    lock = SessionLock.take(canonicalTempDir)
    assertEquals(14, run("--detach").statusCode)
    terminal.assertEmittedInOrder("does not answer")
    assertEquals(emptyList<List<String>>(), started)
  }

  @Test
  fun `the session in the background ends without a word where one runs`() {
    session(ready)
    assertEquals(Detach.RUNS_ALREADY, run("--detached").statusCode)
    assertEquals(emptyList<String>(), terminal.writes)
    assertEquals(emptyList<DevOptions>(), sessions)
  }

  @Test
  fun `the session in the background doesn't say its name again`() {
    assertEquals(0, run("--detached").statusCode)
    assertTrue(sessions.single().inBackground)
    assertEquals(emptyList<List<String>>(), started)
    assertFalse("Propel Dev" in terminal.raw, terminal.raw)
    assertFalse("--detached" in run("--help").output, "nobody is to type it")
  }

  private val ready = SessionRecord(server = "ins_1", address = ADDRESS)

  private companion object {
    const val ADDRESS = "127.0.0.1:25565"
    const val RECIPE = "[server]\ntype = \"paper@26.3\"\neula = true\n"
  }
}
