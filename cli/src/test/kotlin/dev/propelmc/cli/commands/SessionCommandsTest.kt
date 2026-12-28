package dev.propelmc.cli.commands

import com.github.ajalt.clikt.testing.CliktCommandTestResult
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.propelmc.cli.session.LookRequests
import dev.propelmc.cli.session.RoundProblem
import dev.propelmc.cli.session.SessionLock
import dev.propelmc.cli.session.SessionLog
import dev.propelmc.cli.session.SessionRecord
import dev.propelmc.cli.session.SessionRequest
import dev.propelmc.cli.testing.RenderTestBase
import dev.propelmc.cli.ui.RecordingTerminal
import dev.propelmc.cli.ui.assertEmittedInOrder
import dev.propelmc.cli.ui.assertViewClosed
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout

/**
 * What `propel dev status`, `reload`, `stop` and `logs` take and say. `RunningSessionTest` has how
 * a session answers them.
 */
@Timeout(60)
class SessionCommandsTest : RenderTestBase() {

  private lateinit var terminal: RecordingTerminal
  private var lock: SessionLock? = null
  private val requests = LookRequests(::looked).apply { start() }

  /** What the session of a test does once it was asked for it. */
  private val answers = mutableMapOf<SessionRequest, () -> Unit>()

  private fun looked(): Boolean {
    SessionRequest.takeAll(canonicalTempDir).forEach { it.use { answers[it.request]?.invoke() } }
    return true
  }

  @AfterEach
  fun endSession() {
    requests.close()
    lock?.close()
  }

  private fun run(command: String, vararg args: String): CliktCommandTestResult {
    val (ui, screen) = newUi(isTty = false)
    terminal = screen
    return DevCommand(ui, newPrompts(screen), environmentOf()) {}.result(command, *args)
  }

  private fun session(record: SessionRecord) {
    lock = lock ?: checkNotNull(SessionLock.take(canonicalTempDir))
    SessionRecord.Keeper(canonicalTempDir, newUi().first, requests.port).write(record)
  }

  private fun endedWith(record: SessionRecord?) {
    record?.let(::session)
    lock?.close()
    lock = null
  }

  private fun printed() = terminal.data.joinToString("\n")

  private fun json(text: String = printed()): JsonObject = JsonParser.parseString(text).asJsonObject

  private fun errorOf(result: CliktCommandTestResult) = json(result.stderr).getAsJsonObject("error")

  private val ready =
      SessionRecord(
          server = "ins_1",
          codeFrom = System.currentTimeMillis() - 192_000,
          address = "127.0.0.1:25565",
          ports = listOf(SessionRecord.Port(8110, "127.0.0.1:8111")),
      )
  private val broken = RoundProblem("build_failed", "The last build failed", listOf("A.java:3: no"))

  // ── status ──────────────────────────────────────────────────────────

  @Test
  fun `status says whether it is ready, and where to join`() {
    session(ready)
    assertEquals(0, run("status").statusCode)
    val lines = terminal.data
    assertTrue(
        Regex("Ready: the server has the code from 3m\\d\\ds ago").matches(lines[0]),
        lines[0],
    )
    assertEquals(listOf("Join: 127.0.0.1:25565", "Port 8110: 127.0.0.1:8111"), lines.drop(1))
    assertEquals(emptyList<String>(), terminal.writes)

    session(ready.copy(working = true))
    assertEquals(0, run("status").statusCode)
    val working = "Working: the server does not have what was last saved yet"
    assertEquals(listOf(working) + lines.drop(1), terminal.data)
  }

  @Test
  fun `status of one that has failed is an answer, too`() {
    session(ready.copy(problem = broken))
    assertEquals(0, run("status").statusCode)
    val lines = terminal.data
    assertEquals(listOf("Not ready: The last build failed", "  A.java:3: no"), lines.take(2))
    assertTrue(lines[2].startsWith("The server still runs the code from 3m"), lines[2])
    assertEquals("Join: 127.0.0.1:25565", lines[3])

    session(SessionRecord())
    assertEquals(0, run("status").statusCode)
    val nothing = "Not ready: The plugin is not running on any server"
    assertEquals(listOf(nothing, "The next save starts another server"), terminal.data)

    session(SessionRecord(startedOver = "world"))
    run("status")
    val left = "The next save starts another server. The world was started over"
    assertEquals(listOf(nothing, left), terminal.data)
    run("status", "--json")
    assertEquals("world", json().get("started_over").asString)
  }

  @Test
  fun `status of one that is ready says what was started over as well`() {
    val data = ready.copy(startedOver = "data", startedOverPlugins = listOf("Trains", "Vault"))
    for ((record, text) in
        listOf(
            ready.copy(startedOver = "world") to "The world was started over",
            data to "The data of Trains, Vault was started over",
            data.copy(startedOverPlugins = emptyList()) to
                "No other plugin had any data to start over",
        )) {
      session(record)
      run("status")
      assertTrue(terminal.data[0].startsWith("Ready: "), terminal.data[0])
      assertEquals(listOf(text, "Join: 127.0.0.1:25565"), terminal.data.subList(1, 3))
      run("status", "--json")
      assertEquals(record.startedOver, json().get("started_over").asString)
      val plugins = json().getAsJsonArray("started_over_plugins")?.map { it.asString }
      assertEquals(record.startedOverPlugins, plugins)
    }
  }

  @Test
  fun `status for programs has all of it, and leaves out what there is not`() {
    session(ready)
    assertEquals(0, run("status", "--json").statusCode)
    val pid = ProcessHandle.current().pid()
    val expected =
        """
        {"state":"ready","server":"ins_1","address":"127.0.0.1:25565","code_from":${ready.codeFrom},
         "ports":[{"number":8110,"address":"127.0.0.1:8111"}],"pid":$pid}
        """
    assertEquals(json(expected), json())

    session(ready.copy(working = true, problem = broken))
    run("status", "--json")
    assertEquals("working", json().get("state").asString)
    assertFalse(json().has("problem"), "that is of the last round, and this one isn't over")

    session(SessionRecord(problem = broken))
    assertEquals(0, run("status", "--json").statusCode)
    val problem =
        """{"code":"build_failed","message":"The last build failed","lines":["A.java:3: no"]}"""
    assertEquals(json("""{"state":"failed","problem":$problem,"pid":$pid}"""), json())
  }

  @Test
  fun `status --wait is ready or fails as exec does`() {
    session(ready.copy(working = true))
    val answer = CompletableFuture.supplyAsync { run("status", "--wait", "--json") }
    Thread.sleep(200)
    assertFalse(answer.isDone)
    session(ready)
    assertEquals(0, answer.get(10, TimeUnit.SECONDS).statusCode)
    assertEquals("ready", json().get("state").asString)

    session(ready.copy(problem = broken))
    assertEquals(12, run("status", "--wait").statusCode)
    terminal.assertEmittedInOrder("The last build failed", "A.java:3: no", "The server still runs")
    terminal.assertViewClosed()
    assertEquals("", printed())
    val failed = run("status", "--wait", "--json")
    assertEquals(12, failed.statusCode)
    assertEquals("build_failed", errorOf(failed).get("code").asString)
    val lines = errorOf(failed).getAsJsonObject("details").getAsJsonArray("lines")
    assertEquals(listOf("A.java:3: no"), lines.map { it.asString })
  }

  @Test
  fun `without a session it says how to start one`() {
    for (command in listOf("status", "reload")) {
      assertEquals(14, run(command).statusCode)
      terminal.assertEmittedInOrder("No 'propel dev' is running", "Start one there with")
      assertEquals("not_found", errorOf(run(command, "--json")).get("code").asString)
    }
  }

  /** For whoever could not wait for the reload that was to do that. */
  @Test
  fun `status says what was to start over and did not`() {
    session(ready.copy(kept = "world"))
    run("status")
    assertEquals("The world was kept, as nobody waited any more", terminal.data[1])
    run("status", "--json")
    assertEquals("world", json().get("kept").asString)
    session(ready.copy(problem = broken, kept = "data"))
    run("status")
    val left = terminal.data[2]
    assertTrue(left.endsWith("The data was kept: ask again once that is put right"), left)
  }

  @Test
  fun `one in the background that never was ready is gone, but not without a word`() {
    endedWith(SessionRecord(startProblem = broken))
    for (command in listOf("status", "reload")) {
      assertEquals(12, run(command).statusCode)
      terminal.assertEmittedInOrder(
          "The last 'propel dev --detach' did not get ready: The last build failed",
          "A.java:3: no",
          "Nothing runs in the background now. Put that right and start it again",
      )
      assertEquals("build_failed", errorOf(run(command, "--json")).get("code").asString)
    }
    assertEquals(0, run("stop", "--json").statusCode)
    assertEquals("""{"stopped":false}""", printed())
  }

  // ── reload ──────────────────────────────────────────────────────────

  /** A session in the background may be told to answer so, and `logs` is where people look. */
  @Test
  fun `an error that goes out as JSON is in the log in words`() {
    val (ui, screen) = newUi(isTty = false)
    val log = mutableListOf<String>()
    ui.copyTo(log::add)
    val command = DevCommand(ui, newPrompts(screen), environmentOf()) {}
    assertEquals(14, command.result("status", "--json").statusCode)
    assertEquals(listOf("No 'propel dev' is running in this project"), log)
  }

  @Test
  fun `reload answers as status --wait does`() {
    session(ready)
    answers[SessionRequest.RELOAD] = { session(ready.copy(server = "ins_2")) }
    assertEquals(0, run("reload", "--json").statusCode)
    assertEquals("ins_2", json().get("server").asString)
    assertEquals(0, run("reload").statusCode)
    assertTrue(printed().startsWith("Ready: "), printed())

    answers[SessionRequest.RELOAD] = { session(ready.copy(problem = broken)) }
    assertEquals(12, run("reload").statusCode)
    terminal.assertEmittedInOrder("The last build failed", "A.java:3: no")
  }

  @Test
  fun `reload --fresh-world and --fresh-data ask for just that`() {
    session(ready)
    val asked = mutableListOf<SessionRequest>()
    for (request in SessionRequest.entries) answers[request] = { asked += request }
    assertEquals(0, run("reload", "--fresh-data").statusCode)
    assertEquals(0, run("reload", "--fresh-world", "--json").statusCode)
    assertEquals("ready", json().get("state").asString)
    assertEquals(0, run("reload", "--fresh-data", "--fresh-world").statusCode)
    val expected = listOf(SessionRequest.FRESH_DATA) + List(2) { SessionRequest.FRESH_WORLD }
    assertEquals(expected, asked)
  }

  @Test
  fun `--timeout ends the wait and not the session, and says what that is at`() {
    val working = SessionRecord(working = true, doing = "Building the plugin")
    session(working)
    answers[SessionRequest.RELOAD] = {}
    val waits =
        listOf(listOf("status", "--timeout", "200ms"), listOf("reload", "--timeout", "200ms"))
    for (wait in waits) {
      assertEquals(10, run(wait.first(), *wait.drop(1).toTypedArray()).statusCode, "$wait")
      terminal.assertEmittedInOrder(
          "Still working after 200ms: Building the plugin",
          "It goes on. 'propel dev status --wait' waits for it again",
      )
      val error = errorOf(run(wait.first(), *wait.drop(1).toTypedArray(), "--json"))
      assertEquals("timeout", error.get("code").asString)
      val details = error.getAsJsonObject("details")
      assertEquals("working", details.get("state").asString)
      assertEquals("Building the plugin", details.get("doing").asString)
    }
    assertEquals(0, run("status").statusCode)
    assertEquals("  Building the plugin", terminal.data[1])
    run("status", "--json")
    assertEquals("Building the plugin", json().get("doing").asString)

    session(ready)
    assertEquals(0, run("status", "--wait", "--timeout", "1").statusCode)
    assertEquals(14, run("status", "--timeout", "soon").statusCode)
  }

  // ── stop ────────────────────────────────────────────────────────────

  @Test
  fun `stop returns once the session has ended`() {
    session(ready)
    answers[SessionRequest.STOP] = {
      file(".propel/session.json").delete()
      endedWith(null)
    }
    assertEquals(0, run("stop").statusCode)
    terminal.assertEmittedInOrder("The session has ended, and its world is saved")
    terminal.assertViewClosed()

    session(ready)
    assertEquals(0, run("stop", "--json").statusCode)
    assertEquals("""{"stopped":true}""", printed())
  }

  @Test
  fun `stop where nothing runs has nothing to do`() {
    assertEquals(0, run("stop").statusCode)
    terminal.assertEmittedInOrder("No 'propel dev' is running in this project")
    assertEquals(0, run("stop", "--json").statusCode)
    assertEquals("""{"stopped":false}""", printed())
  }

  @Test
  fun `stop fails when the world is lost`() {
    val lost = RoundProblem("flush_failed", "The world could not be saved: no room")
    session(ready)
    answers[SessionRequest.STOP] = { endedWith(SessionRecord(problem = lost)) }
    assertEquals(11, run("stop").statusCode)
    terminal.assertEmittedInOrder("The world could not be saved: no room")
    // It was killed, as by the system, before it could say so.
    session(ready)
    answers[SessionRequest.STOP] = { endedWith(ready) }
    val failed = errorOf(run("stop", "--json"))
    assertEquals("flush_failed", failed.get("code").asString)
    assertTrue("since it was last saved is lost" in failed.get("message").asString, "$failed")
  }

  @Test
  fun `stop does not say that a world is saved that nobody knows of`() {
    session(ready)
    answers[SessionRequest.STOP] = {
      SessionRecord.clear(canonicalTempDir)
      endedWith(null)
    }
    assertEquals(11, run("stop").statusCode)
    terminal.assertEmittedInOrder("whether its world was saved is not known", "propel dev logs")
  }

  // ── logs ────────────────────────────────────────────────────────────

  @Test
  fun `logs prints what the session has said, as much as is asked for`() {
    lock = checkNotNull(SessionLock.take(canonicalTempDir))
    val log = SessionLog(canonicalTempDir)
    listOf("one", "", "three").forEach(log::add)
    assertEquals(0, run("logs").statusCode)
    assertEquals(listOf("one", "", "three"), terminal.data)
    assertEquals(emptyList<String>(), terminal.writes)
    run("logs", "--tail", "2")
    assertEquals(listOf("", "three"), terminal.data)
    run("logs", "--tail", "0")
    assertEquals(emptyList<String>(), terminal.data)
    assertEquals(0, run("logs", "--json", "--tail", "2").statusCode)
    assertEquals("""{"lines":["","three"]}""", printed())
  }

  @Test
  fun `logs of a session that is over says so, and is no failure`() {
    file(".propel").mkdirs()
    SessionLog(canonicalTempDir).add("one")
    assertEquals(0, run("logs").statusCode)
    assertEquals(listOf("one"), terminal.data)
    assertTrue(terminal.writes.any { "That session has ended" in it }, terminal.raw)
  }

  @Test
  fun `logs refuses what it cannot do`() {
    assertEquals(14, run("logs").statusCode)
    terminal.assertEmittedInOrder("No 'propel dev' has run in this project", "Start one with")
    assertEquals(14, run("logs", "--tail", "-1").statusCode)
    val both = run("logs", "-f", "--json")
    assertEquals(14, both.statusCode)
    assertEquals("invalid_argument", errorOf(both).get("code").asString)
  }

  @Test
  fun `logs -f goes on until the session ends, with its last words`() {
    lock = checkNotNull(SessionLock.take(canonicalTempDir))
    val log = SessionLog(canonicalTempDir)
    listOf("old", "one").forEach(log::add)
    val answer = CompletableFuture.supplyAsync { run("logs", "-f", "--tail", "1") }
    fun awaitLines(count: Int) {
      val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
      while (!::terminal.isInitialized || terminal.data.size < count) {
        check(System.nanoTime() < deadline) { "only ${terminal.data}" }
        Thread.sleep(5)
      }
    }
    awaitLines(1)
    log.add("two")
    awaitLines(2)
    assertFalse(answer.isDone)
    endedWith(null)
    log.add("the end")
    assertEquals(0, answer.get(10, TimeUnit.SECONDS).statusCode)
    assertEquals(listOf("one", "two", "the end"), terminal.data)
  }

  @Test
  fun `logs -f ends when nobody reads it any more, as with head`() {
    lock = checkNotNull(SessionLock.take(canonicalTempDir))
    SessionLog(canonicalTempDir).add("one")
    val (ui, screen) = newUi(isTty = false)
    screen.isDataRead = false
    val command = LogsCommand(ui, environmentOf())
    val answer = CompletableFuture.supplyAsync { command.exitCode("-f") }
    assertEquals(0, answer.get(10, TimeUnit.SECONDS))
  }
}
