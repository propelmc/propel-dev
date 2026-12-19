package dev.propelmc.cli.session

import dev.propelmc.cli.config.RequestedMode
import dev.propelmc.cli.propel.ExecRequest
import dev.propelmc.cli.propel.ExecResult
import dev.propelmc.cli.propel.PropelApiException
import dev.propelmc.cli.session.NoServerException.Reason
import dev.propelmc.cli.testing.FakeCompanion
import dev.propelmc.cli.testing.SessionTestBase
import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Console commands for the server of a session, across everything the session does to it. */
internal class RunningServerTest : SessionTestBase() {

  private fun exec(line: String, expect: String? = null, timeoutMs: Long = 5_000): ExecResult =
      RunningServer(project, host::client).exec(ExecRequest(line, expect, timeoutMs))

  private fun execMeanwhile(line: String, expect: String? = null) = CompletableFuture.supplyAsync {
    exec(line, expect)
  }

  private fun <T> CompletableFuture<T>.soon(): T = get(10, TimeUnit.SECONDS)

  private fun refused(act: () -> Unit) = assertThrows(NoServerException::class.java, act).reason

  private fun record() = SessionRecord.read(project)

  private fun sayWhoAnswers() {
    host.console = { server, line -> listOf("${server.id} ran $line") }
  }

  @Test
  fun `a command goes to the server that the plugin runs on`() {
    sayWhoAnswers()
    beginAndWatch()
    assertEquals(listOf("ins_1 ran shop list"), exec("shop list").lines)
    assertTrue(exec("shop list", expect = "ran s").matched)
  }

  @Test
  fun `natively it does too`() {
    write("build/libs/shop-1.0.jar", "a jar")
    sayWhoAnswers()
    beginAndWatch(mode = RequestedMode.NATIVE)
    assertEquals(listOf("${host.live?.id} ran list"), exec("list").lines)
  }

  @Test
  fun `without a session there is no server, whatever one that was killed has left`() {
    assertEquals(Reason.NO_SESSION, refused { exec("list") })
    write(".propel/session.json", """{"server":"ins_1"}""")
    assertEquals(Reason.NO_SESSION, refused { exec("list") })
    write(".propel/session.lock", "")
    assertEquals(Reason.NO_SESSION, refused { exec("list") })
    assertEquals(emptyList<String>(), host.calls, "Propel is not even woken")
  }

  @Test
  fun `a session that says nothing of use is not waited for without end`() {
    beginAndWatch()
    write(".propel/session.json", "{half of a")
    assertEquals(Reason.SILENT_SESSION, refused { exec("list") })
  }

  @Test
  fun `it waits for the plugin when the server is only just starting`() {
    sayWhoAnswers()
    host.buildGate = CountDownLatch(1)
    begin()
    awaiting("a session") { record()?.working == true }
    val answer = execMeanwhile("list")
    Thread.sleep(200)
    assertFalse(answer.isDone)
    round(WATCHING) { host.buildGate.countDown() }
    assertEquals(listOf("ins_1 ran list"), answer.soon().lines)
  }

  @Test
  fun `a command that a reload interrupts goes to the next server`() {
    host.console = { server, line ->
      if (server.id == "ins_1") emptyList() else listOf("${server.id} ran $line")
    }
    beginAndWatch()
    val answer = execMeanwhile("shop list", expect = "ran shop")
    awaiting("the command") { "exec shop list" in host.events }
    round(WATCHING) { save(1, "added") }
    assertEquals(listOf("ins_2 ran shop list"), answer.soon().lines)
    assertEquals(2, host.events.count { it == "exec shop list" })
  }

  @Test
  fun `a patch replaces no server, so that the command is not run again`() {
    beginAndWatch()
    val answer = execMeanwhile("shop list", expect = "never")
    awaiting("the command") { "exec shop list" in host.events }
    round(WATCHING) { save(body = 2) }
    val e = assertThrows(ExecutionException::class.java) { answer.soon() }.cause
    assertEquals(PropelApiException.EXPECT_NOT_MATCHED, (e as PropelApiException).code)
    assertEquals(1, host.events.count { it == "exec shop list" })
  }

  @Test
  fun `what was expected and never came is an error with what came instead`() {
    sayWhoAnswers()
    beginAndWatch()
    val e = assertThrows(PropelApiException::class.java) { exec("list", "never", timeoutMs = 100) }
    assertEquals(PropelApiException.EXPECT_NOT_MATCHED, e.code)
    assertEquals(listOf("ins_1 ran list"), e.output)
  }

  @Test
  fun `a build that fails leaves the old server, which still answers`() {
    sayWhoAnswers()
    beginAndWatch()
    gradle.compiles = false
    round(WAITING) { save(body = 2) }
    assertEquals(listOf("ins_1 ran list"), exec("list").lines)
  }

  @Test
  fun `a plugin that does not load is on no server`() {
    host.behavior = FakeCompanion.Behavior(loadProblem = "no")
    round(WAITING) { begin() }
    assertEquals(Reason.NO_SERVER, refused { exec("list") })
  }

  @Test
  fun `a server that crashed is said to have, also before the session has noticed`() {
    beginAndWatch()
    host.console = { server, _ -> emptyList<String>().also { server.end() } }
    assertEquals(Reason.CRASHED, refused { exec("crash", expect = "bye") })
    assertEquals(Reason.CRASHED, refused { exec("list") })
    host.console = { _, _ -> listOf("back") }
    round(WATCHING) { save(body = 2) }
    assertEquals(listOf("back"), exec("list").lines)
  }

  @Test
  fun `a save that comes while Propel wakes up is waited for too`() {
    sayWhoAnswers()
    beginAndWatch()
    val slowly = {
      round(WATCHING) { save(1, "added") }
      host.client()
    }
    val answer = RunningServer(project, slowly).exec(ExecRequest("list", null, 5_000))
    assertEquals(listOf("ins_2 ran list"), answer.lines)
  }

  @Test
  fun `the end of the session is the end of the command`() {
    beginAndWatch()
    val answer = execMeanwhile("shop list", expect = "never")
    awaiting("the command") { "exec shop list" in host.events }
    running().stop()
    val e = assertThrows(ExecutionException::class.java) { answer.soon() }.cause
    assertEquals(Reason.NO_SESSION, (e as NoServerException).reason)
    assertNull(record())
    assertFalse(file(".propel/${SessionRecord.FILE}").exists())
  }

  @Test
  fun `a second session that is refused leaves the record of the first`() {
    beginAndWatch()
    val before = record()
    val second = begin()
    second.thread.join(5_000)
    assertTrue(second.failure is SessionFailedException)
    assertEquals(before, record())
    assertNotEquals(null, before?.server)
  }

  @Test
  fun `a record that cannot be written costs the session one warning`() {
    File(project, ".propel/${SessionRecord.FILE}/in-the-way").mkdirs()
    beginAndWatch()
    round(WATCHING) { save(body = 2) }
    assertEquals(1, timesSaid("'propel dev exec' will not find this session"))
  }
}
