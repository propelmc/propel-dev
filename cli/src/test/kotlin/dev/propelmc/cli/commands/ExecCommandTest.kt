package dev.propelmc.cli.commands

import com.github.ajalt.clikt.testing.CliktCommandTestResult
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.propelmc.cli.propel.CreateSnapshotRequest
import dev.propelmc.cli.propel.InvalidPropelHostException
import dev.propelmc.cli.propel.PropelClient
import dev.propelmc.cli.propel.PropelProtocolException
import dev.propelmc.cli.propel.PropelTooOldException
import dev.propelmc.cli.propel.PropelUnreachableException
import dev.propelmc.cli.propel.SpawnRequest
import dev.propelmc.cli.session.LookRequests
import dev.propelmc.cli.session.RoundProblem
import dev.propelmc.cli.session.SessionLock
import dev.propelmc.cli.session.SessionRecord
import dev.propelmc.cli.testing.FakePropelHost
import dev.propelmc.cli.testing.RenderTestBase
import dev.propelmc.cli.ui.RecordingTerminal
import dev.propelmc.cli.ui.assertEmittedInOrder
import dev.propelmc.cli.ui.assertViewClosed
import java.io.IOException
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** What `propel dev exec` takes and says. `RunningServerTest` has how it finds the server. */
class ExecCommandTest : RenderTestBase() {

  private val host = FakePropelHost()
  private lateinit var terminal: RecordingTerminal

  private var lock: SessionLock? = null
  private val requests = LookRequests { true }.apply { start() }

  @AfterEach
  fun endPropel() {
    requests.close()
    lock?.close()
    host.close()
  }

  private fun run(
      vararg args: String,
      environment: Map<String, String> = emptyMap(),
      propel: () -> PropelClient = host::client,
  ): CliktCommandTestResult {
    val (ui, screen) = newUi(isTty = false)
    terminal = screen
    return ExecCommand(ui, environmentOf(environment), propel).result(*args)
  }

  /** A session that has come to rest with a server that answers [lines]. */
  private fun serverThatSays(vararg lines: String) {
    host.console = { _, _ -> lines.toList() }
    val id =
        host.client().use { client ->
          client.spawnInstance(SpawnRequest(snapshot = snapshot(client), name = "dev-1")).id
        }
    sessionWith(SessionRecord(server = id))
  }

  private fun sessionWith(record: SessionRecord) {
    lock = checkNotNull(SessionLock.take(canonicalTempDir))
    write(record)
  }

  private fun write(record: SessionRecord) {
    SessionRecord.Keeper(canonicalTempDir, newUi().first, requests.port).write(record)
  }

  private fun snapshot(client: PropelClient) =
      client.createSnapshot(CreateSnapshotRequest("[server]")).id

  private fun json(text: String): JsonObject = JsonParser.parseString(text).asJsonObject

  /** What a script reads. */
  private fun printed() = terminal.data.joinToString("\n")

  /** What is for people alone. */
  private fun drawn() = terminal.writes.joinToString("\n") { it.trimEnd() }.trim()

  @Test
  fun `prints what the server logged and nothing else`() {
    serverThatSays("[12:00:00 INFO]: one", "[12:00:00 INFO]: two")
    assertEquals(0, run("shop list").statusCode)
    assertEquals("[12:00:00 INFO]: one\n[12:00:00 INFO]: two", printed())
    assertEquals(emptyList<String>(), terminal.writes)
  }

  @Test
  fun `with --expect it prints the line that matched`() {
    serverThatSays("loading", "3 shops", "done")
    assertEquals(0, run("shop list", "--expect", "\\d+ shops").statusCode)
    assertEquals("3 shops", printed())
  }

  @Test
  fun `a line that never comes is 10, and shows what came`() {
    serverThatSays("no shops")
    assertEquals(10, run("shop list", "--expect", "\\d+ shops", "--timeout", "50ms").statusCode)
    terminal.assertEmittedInOrder(
        "\"shop list\" printed nothing that matches \"\\d+ shops\"",
        "no shops",
    )
    terminal.assertViewClosed()
    assertEquals("", printed())
  }

  @Test
  fun `its JSON is that of Propel Box`() {
    serverThatSays("3 shops", "done")
    assertEquals(0, run("shop list", "--expect", "shops", "--json").statusCode)
    val found = """{"line":"shop list","expect":"shops","matched":"3 shops","lines":["3 shops"]}"""
    assertEquals(json(found), json(printed()))

    assertEquals(0, run("shop list", environment = mapOf("PROPEL_JSON" to "1")).statusCode)
    val all = """{"line":"shop list","expect":null,"matched":null,"lines":["3 shops","done"]}"""
    assertEquals(json(all), json(printed()))

    val failed = run("shop list", "--json", "--expect", "never", "--timeout", "50ms")
    assertEquals(10, failed.statusCode)
    assertEquals("", printed())
    val error = json(failed.stderr).getAsJsonObject("error")
    assertEquals("expect_not_matched", error.get("code").asString)
    assertEquals(false, error.get("retryable").asBoolean)
    assertEquals(2, error.getAsJsonObject("details").getAsJsonArray("lines").size())
  }

  private fun serverWhereItThrows() =
      serverThatSays(
          "[12:00:01 INFO]: loading",
          "[12:00:01 ERROR]: Command exception: /shop load",
          "java.lang.IllegalStateException: no shop",
          "\tat shop.Shop.load(Shop.java:18)",
      )

  @Test
  fun `a command that threw is 12, with its answer printed`() {
    serverWhereItThrows()
    assertEquals(12, run("shop load").statusCode)
    assertEquals(4, terminal.data.size)
    assertTrue("\"shop load\" threw java.lang.IllegalStateException: no shop" in drawn(), drawn())
    assertFalse("Shop.java" in drawn(), "that was printed")
    terminal.assertViewClosed()

    val failed = run("shop load", "--json", "--allow-old")
    assertEquals(12, failed.statusCode)
    assertEquals("", printed())
    val error = json(failed.stderr).getAsJsonObject("error")
    assertEquals("command_failed", error.get("code").asString)
    val details = error.getAsJsonObject("details")
    assertEquals("java.lang.IllegalStateException: no shop", details.get("exception").asString)
    assertEquals(4, details.getAsJsonArray("lines").size())
    assertEquals(false, details.get("old_code").asBoolean)
  }

  @Test
  fun `a line that is expected counts only before what is logged of the exception`() {
    serverWhereItThrows()
    fun ends(expect: String) = run("shop load", "--expect", expect, "--timeout", "50ms").statusCode
    assertEquals(0, ends("loading"))
    for (late in listOf("exception: /shop", "ERROR", "no shop", "Shop", "sold")) {
      assertEquals(12, ends(late), late)
      assertEquals("", printed())
      terminal.assertEmittedInOrder("threw java.lang.IllegalStateException: no shop")
    }
    assertTrue("Shop.java:18" in drawn(), "where it was: ${drawn()}")
  }

  @Test
  fun `a warning that is expected is what was asked for, whatever comes after it`() {
    val warning = "[12:00:01 WARN]: 2 shops are empty"
    val other = listOf("[12:00:01 ERROR]: other", "\tat a.B.c(B.java:1)")
    serverThatSays(warning)
    for (after in listOf(emptyList(), other)) {
      host.console = { _, _ -> listOf(warning) + after }
      assertEquals(0, run("shop load", "--expect", "are empty").statusCode)
      assertEquals(warning, printed())
    }
  }

  @Test
  fun `without a session it says how to start one`() {
    assertEquals(14, run("list").statusCode)
    terminal.assertEmittedInOrder("No 'propel dev' is running", "Start one there with 'propel dev'")
    terminal.assertViewClosed()
    val error = json(run("list", "--json").stderr).getAsJsonObject("error")
    assertEquals("not_found", error.get("code").asString)
    assertEquals("Start one there with 'propel dev'", error.get("hint").asString)
  }

  @Test
  fun `without a server that has the plugin it is 12`() {
    sessionWith(SessionRecord())
    assertEquals(12, run("list").statusCode)
    terminal.assertEmittedInOrder("The plugin is not running on any server")
  }

  @Test
  fun `a server that crashed is 11`() {
    sessionWith(SessionRecord(problem = RoundProblem("guest_crashed", "The server stopped")))
    assertEquals(11, run("list").statusCode)
    terminal.assertEmittedInOrder("The server stopped", "The next save starts another server")
  }

  @Test
  fun `a build that failed is 12, with the reason and the code that still runs`() {
    serverThatSays("old")
    val failed = RoundProblem("build_failed", "The last build failed", listOf("A.java:3: no"))
    val since = System.currentTimeMillis() - 192_000
    val id = checkNotNull(SessionRecord.read(canonicalTempDir)?.server)
    write(SessionRecord(server = id, codeFrom = since, problem = failed))

    assertEquals(12, run("list").statusCode)
    terminal.assertEmittedInOrder("The last build failed", "A.java:3: no", "The server still runs")
    terminal.assertViewClosed()
    val error = json(run("list", "--json").stderr).getAsJsonObject("error")
    assertEquals("build_failed", error.get("code").asString)
    assertEquals("The last build failed", error.get("message").asString)
    // It takes the test a few seconds at the most to get here.
    val hint = Regex("The server still runs the code from 3m\\d\\ds ago. For that, add --allow-old")
    assertTrue(hint.matches(error.get("hint").asString), "$error")
    val lines = error.getAsJsonObject("details").getAsJsonArray("lines")
    assertEquals(listOf("A.java:3: no"), lines.map { it.asString })

    val old = run("list", "--allow-old")
    assertEquals(0, old.statusCode)
    assertEquals("old", printed())
    val note = Regex("The last build failed, so this is from the code of 3m\\d\\ds ago")
    assertTrue(note.containsMatchIn(drawn()), drawn())

    val unmatched = run("list", "--allow-old", "--expect", "new", "--timeout", "50ms")
    assertEquals(10, unmatched.statusCode)
    assertTrue(note.containsMatchIn(drawn()), drawn())
  }

  @Test
  fun `only the end of a long build is shown, but every problem of a recipe`() {
    val lines = (1..20).map { "line $it." }
    fun shownOf(code: String): List<String> {
      sessionWith(SessionRecord(problem = RoundProblem(code, "it failed", lines)))
      run("list")
      lock?.close()
      return lines.filter { it in drawn() }
    }
    assertEquals(lines.takeLast(15), shownOf(RoundProblem.BUILD_FAILED))
    assertEquals(lines, shownOf("recipe_invalid"))
  }

  @Test
  fun `with nothing old about it, --allow-old says nothing`() {
    serverThatSays("new")
    run("list", "--allow-old")
    assertEquals("new", printed())
    assertEquals("", drawn())
    val unmatched = run("list", "--allow-old", "--expect", "old", "--timeout", "50ms")
    assertEquals(10, unmatched.statusCode)
    assertFalse("so this is from the code" in drawn(), drawn())
  }

  @Test
  fun `in JSON it says whether it was, also when the line never came`() {
    serverThatSays("some")
    val id = checkNotNull(SessionRecord.read(canonicalTempDir)?.server)
    for (problem in listOf(null, RoundProblem("build_failed", "The last build failed"))) {
      write(SessionRecord(server = id, problem = problem))
      val answer = run("list", "--allow-old", "--json")
      assertEquals("", answer.stderr + drawn())
      assertEquals(problem != null, json(printed()).get("old_code").asBoolean)

      val failed = run("list", "--allow-old", "--json", "--expect", "none", "--timeout", "50ms")
      assertEquals(10, failed.statusCode)
      val details = json(failed.stderr).getAsJsonObject("error").getAsJsonObject("details")
      assertEquals(problem != null, details.get("old_code").asBoolean)
      assertEquals("some", details.getAsJsonArray("lines").single().asString)
    }
  }

  @Test
  fun `without Propel it is 13`() {
    serverThatSays()
    val gone = { throw PropelUnreachableException("nobody there") }
    assertEquals(13, run("list", propel = gone).statusCode)
    terminal.assertEmittedInOrder("nobody there", "propel doctor")
    val error = json(run("list", "--json", propel = gone).stderr).getAsJsonObject("error")
    assertEquals("daemon_unreachable", error.get("code").asString)
    assertTrue(error.get("retryable").asBoolean)
  }

  @Test
  fun `what else keeps it from Propel has the code of its kind`() {
    serverThatSays()
    val codes =
        mapOf(
            PropelProtocolException("odd") to 13,
            PropelTooOldException(listOf("x")) to 13,
            InvalidPropelHostException("nowhere") to 14,
            IOException("broken") to 1,
        )
    for ((problem, code) in codes) {
      assertEquals(code, run("list", propel = { throw problem }).statusCode, problem.message)
      terminal.assertViewClosed()
    }
  }

  @Test
  fun `what is no console line gets nowhere`() {
    for (wrong in listOf("", "  ", "say a\nop b", "say \u001b[31m")) {
      assertEquals(14, run(wrong).statusCode, wrong)
      terminal.assertEmittedInOrder("The command is one line")
    }
    assertEquals(emptyList<String>(), host.calls)
  }

  /** As `propel dev exec` is run, for what never gets as far as the command. */
  private fun runAll(vararg args: String): Int {
    val (ui, screen) = newUi(isTty = false)
    terminal = screen
    return DevCommand(ui, newPrompts(screen), environmentOf()).exitCode(*args)
  }

  @Test
  fun `arguments that it does not take are 14 too`() {
    assertEquals(14, runAll("exec"))
    terminal.assertEmittedInOrder("Missing argument COMMAND", "propel dev exec --help")
    terminal.assertViewClosed()
    assertEquals(14, runAll("exec", "shop", "list"))
    assertEquals(14, runAll("exec", "list", "--bogus"))
    assertEquals(14, runAll("exec", "list", "--bogus", "--json"))
    assertEquals("", printed() + drawn(), "that goes to stderr, as JSON")
    assertEquals(14, runAll("exec", "shop", "list", "--bogus", "--nope"), "several at once")
    terminal.assertEmittedInOrder("--bogus", "--nope", "propel dev exec --help")
    assertEquals(0, runAll("exec", "--help"))
  }

  @Test
  fun `a timeout is a duration, in seconds where no unit is given`() {
    serverThatSays()
    for (wrong in listOf("soon", "", "-1s")) {
      assertEquals(14, run("list", "--timeout=$wrong").statusCode, wrong)
      terminal.assertEmittedInOrder("is no duration")
    }
    for (right in listOf("30", "2m", " 500ms ", "0")) {
      assertEquals(0, run("list", "--timeout", right).statusCode, right)
    }
  }

  @Test
  fun `the exit codes are those of Propel Box`() {
    val expected =
        mapOf(
            "expect_not_matched" to 10,
            "timeout" to 10,
            "boot_failed" to 11,
            "restore_failed" to 11,
            "guest_crashed" to 11,
            "step_failed" to 11,
            "snapshot_stale" to 11,
            "unsupported_snapshot" to 11,
            "flush_failed" to 11,
            "download_failed" to 11,
            "remote_fetch_failed" to 11,
            "remote_store_failed" to 11,
            "server_busy" to 11,
            "build_failed" to 12,
            "plugin_failed" to 12,
            "plugin_load_failed" to 12,
            "command_failed" to 12,
            "daemon_unreachable" to 13,
            "unauthorized" to 13,
            "version_mismatch" to 13,
            "capacity_exhausted" to 13,
            "env_unsupported" to 13,
            "not_implemented" to 13,
            "infra_kvm_entry_failed" to 13,
            "in_use" to 13,
            "invalid_argument" to 14,
            "recipe_invalid" to 14,
            "not_found" to 14,
            "name_conflict" to 14,
            "durable_ineligible" to 14,
            "cancelled" to 130,
            "internal" to 1,
        )
    assertEquals(expected, expected.mapValues { (code, _) -> ExitCodes.of(code) })
    assertTrue(run("--help").stdout.contains("--expect"))
  }
}
