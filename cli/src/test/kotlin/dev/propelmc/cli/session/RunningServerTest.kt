package dev.propelmc.cli.session

import dev.propelmc.cli.commands.CommandFailed
import dev.propelmc.cli.config.PropelTomlReader
import dev.propelmc.cli.config.RequestedMode
import dev.propelmc.cli.gradle.MetadataResult
import dev.propelmc.cli.propel.ExecRequest
import dev.propelmc.cli.propel.ExecResult
import dev.propelmc.cli.propel.PropelApiException
import dev.propelmc.cli.testing.FakeCompanion
import dev.propelmc.cli.testing.FakeGradleBridge
import dev.propelmc.cli.testing.FakePropelHost
import dev.propelmc.cli.testing.SessionTestBase
import dev.propelmc.cli.util.replaceFile
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Files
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
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout

/** Console commands for the server of a session, across everything the session does to it. */
@Timeout(30) // A command waits for its session however long that takes, and so would a broken one.
internal class RunningServerTest : SessionTestBase() {

  private fun exec(line: String, expect: String? = null, timeoutMs: Long = 5_000): ExecResult {
    val server = RunningServer(project, connect = host::client)
    return server.exec(ExecRequest(line, expect, timeoutMs)).result.also {
      assertNull(server.ranOn?.problem)
    }
  }

  /**
   * The answer of whoever takes old code too, and what the session said of the server it is from.
   */
  private fun execOnOld(line: String): Pair<ExecResult, SessionRecord> {
    val server = RunningServer(project, allowOld = true, connect = host::client)
    val result = server.exec(ExecRequest(line, null, 5_000)).result
    return result to checkNotNull(server.ranOn)
  }

  private fun execMeanwhile(line: String, expect: String? = null) = CompletableFuture.supplyAsync {
    exec(line, expect)
  }

  private fun <T> CompletableFuture<T>.soon(): T = get(10, TimeUnit.SECONDS)

  private fun refusal(act: () -> Unit) = assertThrows(NoServerException::class.java, act)

  private fun refused(act: () -> Unit): String = refusal(act).problem.code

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
    assertEquals(NOT_FOUND, refused { exec("list") })
    write(".propel/session.json", """{"server":"ins_1"}""")
    assertEquals(NOT_FOUND, refused { exec("list") })
    write(".propel/session.lock", "")
    assertEquals(NOT_FOUND, refused { exec("list") })
    assertEquals(emptyList<String>(), host.calls, "Propel is not even woken")
  }

  @Test
  fun `a session that says nothing of use is not waited for without end`() {
    beginAndWatch()
    val ofOlderVersion = """{"working":false,"server":"${host.live?.id}"}"""
    for (record in listOf("{half of a", ofOlderVersion)) {
      write(".propel/session.json", record)
      assertTrue("does not answer" in refusal { exec("list") }.problem.message, record)
    }
  }

  @Test
  fun `one that is suspended is not taken for one with nothing to do`() {
    val lock = checkNotNull(SessionLock.take(project))
    ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { nobodyAccepts ->
      SessionRecord.Keeper(project, ui, nobodyAccepts.localPort).write(SessionRecord(server = "x"))
      val e = refusal {
        RunningServer(project, session = RunningSession(project, 100), connect = host::client)
            .exec(ExecRequest("list", null, 5_000))
      }
      assertTrue("does not answer" in e.problem.message)
      assertTrue("suspended" in e.hint)
    }
    lock.close()
    assertEquals(emptyList<String>(), host.calls)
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
  fun `a save that does not build leaves a command that ran its own answer`() {
    host.console = { _, line -> listOf("no $line here") }
    beginAndWatch()
    val answer = execMeanwhile("shop", expect = "never")
    assertSaid("no shop here")
    gradle.compiles = false
    round(WAITING) { save(body = 2) }
    val e = assertThrows(ExecutionException::class.java) { answer.soon() }.cause
    assertEquals(PropelApiException.EXPECT_NOT_MATCHED, (e as PropelApiException).code)
    assertEquals(listOf("no shop here"), e.output)
  }

  @Test
  fun `what was expected and never came is an error with what came instead`() {
    sayWhoAnswers()
    beginAndWatch()
    val e = assertThrows(PropelApiException::class.java) { exec("list", "never", timeoutMs = 100) }
    assertEquals(PropelApiException.EXPECT_NOT_MATCHED, e.code)
    assertEquals(listOf("ins_1 ran list"), e.output)
  }

  // ── What was saved right before ─────────────────────────────────────

  /** A session that would notice a save by itself long after the test. */
  private fun beginAndSleep() {
    sayWhoAnswers()
    round(WATCHING) { begin(debounceMs = 600_000) }
  }

  @Test
  fun `a command right after a save meets what was saved`() {
    beginAndSleep()
    save(1, "added")
    assertEquals(listOf("ins_2 ran list"), exec("list").lines)
    save(1, "added", "more")
    assertEquals(listOf("ins_3 ran list"), exec("list").lines)
    save(2, "added", "more")
    assertEquals(listOf("ins_3 ran list"), exec("list").lines)
    assertEquals(listOf("instantSwap", "status ready", "exec list"), host.events.takeLast(3))
  }

  @Test
  fun `a library of the project is saved like any other file`() {
    write("libs/api.jar", "one").setLastModified(1)
    file("libs").setLastModified(1)
    gradle.duringBuild = { if (gradle.localLibraries.isEmpty()) gradle.usesJarsIn(file("libs")) }
    beginAndSleep()
    val builds = gradle.calls.size
    exec("list")
    assertEquals(builds, gradle.calls.size, "the first build has seen it")

    write("libs/api.jar", "another")
    exec("list")
    assertEquals(builds + 1, gradle.calls.size)
  }

  @Test
  fun `a build that fetches a library each time comes to an end`() {
    gradle.duringBuild = {
      write("libs/api.jar", "the same each time")
      if (gradle.localLibraries.isEmpty()) gradle.usesJarsIn(file("libs"))
    }
    beginAndSleep()
    save(body = 2)
    exec("list")
    assertTrue(gradle.calls.size <= 3, "${gradle.calls}")
  }

  @Test
  fun `where nothing was saved, nothing is built`() {
    beginAndSleep()
    val builds = gradle.calls.size
    repeat(3) { exec("list") }
    assertEquals(builds, gradle.calls.size)
  }

  @Test
  fun `a change that is none keeps nobody waiting`() {
    write("propel.toml", RECIPE + "plugins = [\"build/libs/shop-1.0.jar\"]\n")
    write("build/libs/shop-1.0.jar", "the plugin itself")
    beginAndSleep()
    val builds = gradle.calls.size
    write("build/libs/shop-1.0.jar", "the plugin itself, built again")
    assertEquals(listOf("ins_1 ran list"), exec("list").lines)
    assertEquals(builds, gradle.calls.size)
  }

  @Test
  fun `several commands at once after a save share one build`() {
    beginAndSleep()
    val builds = gradle.calls.size
    save(1, "added")
    val answers = List(4) { execMeanwhile("list $it") }
    answers.forEachIndexed { i, answer ->
      assertEquals(listOf("ins_2 ran list $i"), answer.soon().lines)
    }
    assertEquals(builds + 1, gradle.calls.size)
  }

  @Test
  fun `what is saved during a build is waited for as well`() {
    beginAndSleep()
    host.events.clear()
    val methods = mutableListOf("added")
    gradle.duringBuild = {
      if (methods.size < 3) {
        methods += "another${methods.size}"
        save(1, *methods.toTypedArray())
      }
    }
    save(1, *methods.toTypedArray())
    exec("list")
    assertEquals(3, host.events.count { it == "status building" }, "${host.events}")
    assertEquals("exec list", host.events.last())
  }

  @Test
  fun `a session that knows of another save does not say that it is done`() {
    beginAndSleep()
    gradle.duringBuild = {
      gradle.duringBuild = {}
      save(1, "added", "more")
      LookRequests.ask(checkNotNull(record()?.port), 5_000)
    }
    save(1, "added")
    val answer = execMeanwhile("list")
    awaiting("work") { record()?.working == true }
    val rounds = mutableSetOf<Long>()
    while (!answer.isDone) record()?.codeFrom?.let(rounds::add)
    answer.soon()
    assertEquals(1, (rounds + record()?.codeFrom).size, "only the last round is said to be done")
  }

  @Test
  fun `the end of the session is the end of the wait for a build`() {
    beginAndSleep()
    val building = CountDownLatch(1)
    gradle.duringBuild = {
      building.countDown()
      awaiting("cancel") { "cancel" in gradle.calls }
    }
    save(1, "added")
    val answer = execMeanwhile("list")
    awaiting("a build") { building.count == 0L }
    running().stop()
    val e = assertThrows(ExecutionException::class.java) { answer.soon() }.cause
    assertEquals(NOT_FOUND, (e as NoServerException).problem.code)
  }

  // ── What did not get to a server ────────────────────────────────────

  @Test
  fun `after a build that failed the old code only answers whoever asks for it`() {
    beginAndSleep()
    val began = checkNotNull(record()?.codeFrom)
    gradle.compiles = false
    save(body = 2)
    repeat(2) { // Also when it is an old story.
      val e = refusal { exec("list") }
      assertEquals(RoundProblem.BUILD_FAILED, e.problem.code)
      assertEquals(listOf(FakeGradleBridge.COMPILE_ERROR), e.problem.lines)
      assertTrue(Regex("The server still runs the code from \\d+s ago.*").matches(e.hint), e.hint)
      assertTrue("--allow-old" in e.hint)
    }
    assertFalse("exec list" in host.events)

    val (answer, server) = execOnOld("list")
    assertEquals(listOf("ins_1 ran list"), answer.lines)
    assertEquals(RoundProblem.BUILD_FAILED, server.problem?.code)
    assertEquals(began, server.codeFrom)

    gradle.compiles = true
    save(body = 3)
    assertEquals(listOf("ins_1 ran list"), exec("list").lines)
    assertNull(execOnOld("list").second.problem)
  }

  @Test
  fun `whoever takes old code still gets the new where that builds`() {
    beginAndSleep()
    save(1, "added")
    assertEquals(listOf("ins_2 ran list"), execOnOld("list").first.lines)
  }

  @Test
  fun `a plugin that cannot be packed is a build that failed`() {
    write("build/libs/shop-1.0.jar", "a jar")
    beginAndWatch(mode = RequestedMode.NATIVE)
    gradle.nextMetadataResult = MetadataResult.TaskFailed(listOf("no space"))
    round(WAITING) { save(1, "added") }
    val problem = refusal { exec("list") }.problem
    assertEquals(RoundProblem.BUILD_FAILED to listOf("no space"), problem.code to problem.lines)
  }

  @Test
  fun `each reason why the old server stays has its own code`() {
    beginAndWatch()
    round(WAITING) { write("propel.toml", "$RECIPE[vm]\nvcpus = 0\n") }
    val recipe = refusal { exec("list") }.problem
    assertEquals(PropelApiException.RECIPE_INVALID, recipe.code)
    assertTrue(recipe.lines.single().startsWith("vm.vcpus"), "$recipe")

    round(WAITING) { write("propel.toml", "$RECIPE[world]\npath = \"nowhere\"\n") }
    assertEquals(PropelApiException.RECIPE_INVALID, refused { exec("list") })

    host.buildProblem = { FakePropelHost.Problem("download_failed", "no network") }
    round(WAITING) { write("propel.toml", "$RECIPE[vm]\nvcpus = 3\n") }
    assertEquals("download_failed", refused { exec("list") })
    host.buildProblem = { null }

    gradle.nextMetadataFastResult = MetadataResult.NoPlugin
    round(WAITING) { write("build.gradle.kts", "// nothing") }
    val gone = refusal { exec("list") }.problem
    assertEquals(RoundProblem.BUILD_FAILED, gone.code)
    assertEquals("There is no plugin in this project any more", gone.message)
  }

  @Test
  fun `a recipe that is refused stays that, whatever is saved after it`() {
    beginAndSleep()
    val refused = listOf("$RECIPE[vm]\nvcpus = 0\n", RECIPE.replace("true", "false"))
    for (recipe in refused) {
      write("propel.toml", recipe)
      assertEquals(PropelApiException.RECIPE_INVALID, refused { exec("list") })
      val others =
          listOf(
              { save(body = 2) },
              { save(1, "added") },
              { write("src/main/resources/config.yml", recipe) },
          )
      for (save in others) {
        save()
        assertEquals(PropelApiException.RECIPE_INVALID, refused { exec("list") })
      }
    }
    assertFalse("exec list" in host.events)
    write("propel.toml", "$RECIPE[vm]\nvcpus = 3\n")
    assertEquals(listOf("ins_2 ran list"), exec("list").lines)
    assertTrue("vcpus = 3" in host.recipes.last(), host.recipes.last())
  }

  @Test
  fun `a recipe that was saved before anybody watched it is the one that counts`() {
    val asRead = PropelTomlReader.readProject(project)
    write("propel.toml", "$RECIPE[vm]\nvcpus = 3\n")
    round(WATCHING) { begin(recipe = asRead, debounceMs = 600_000) }
    assertTrue("vcpus = 3" in host.recipes.last(), host.recipes.last())
  }

  @Test
  fun `a world that cannot be saved leaves a server without the plugin, which is no use`() {
    host.behavior = FakeCompanion.Behavior(pullProblem = "the disk is full")
    beginAndWatch()
    round(WAITING) { save(1, "added") }
    assertEquals(RoundProblem.FLUSH_FAILED, refused { exec("list") })
    assertThrows(NoServerException::class.java) { execOnOld("list") }
  }

  @Test
  fun `a plugin that does not load is on no server`() {
    host.behavior = FakeCompanion.Behavior(loadProblem = "no")
    round(WAITING) { begin() }
    val e = refusal { exec("list") }
    assertEquals(RoundProblem.PLUGIN_FAILED, e.problem.code)
    assertEquals("Shop did not load: no", e.problem.message)
    assertEquals("The next save starts another server", e.hint)
  }

  @Test
  fun `a server that crashed is said to have, also before the session has noticed`() {
    beginAndWatch()
    host.console = { server, _ -> emptyList<String>().also { server.end() } }
    assertEquals(PropelApiException.GUEST_CRASHED, refused { exec("crash", expect = "bye") })
    assertEquals(PropelApiException.GUEST_CRASHED, refused { exec("list") })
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
    val answer =
        RunningServer(project, connect = slowly).exec(ExecRequest("list", null, 5_000)).result
    assertEquals(listOf("ins_2 ran list"), answer.lines)
  }

  @Test
  fun `so is one that the server only takes as a patch`() {
    beginAndSleep()
    val slowly = {
      save(body = 2)
      host.client()
    }
    RunningServer(project, connect = slowly).exec(ExecRequest("list", null, 5_000)).result
    assertEquals(listOf("instantSwap", "status ready", "exec list"), host.events.takeLast(3))
  }

  @Test
  fun `a session that is ending takes no more commands`() {
    host.behavior = FakeCompanion.Behavior(ignores = "pullDelta") // So it takes its time.
    beginAndWatch()
    val end = CompletableFuture.runAsync { running().stop() }
    awaiting("the end") { host.events.any { it.startsWith("pullDelta") } }
    assertEquals(NOT_FOUND, refused { exec("list") })
    assertFalse("exec list" in host.events)
    end.soon()
  }

  @Test
  fun `the end of the session is the end of the command`() {
    beginAndWatch()
    val answer = execMeanwhile("shop list", expect = "never")
    awaiting("the command") { "exec shop list" in host.events }
    running().stop()
    val e = assertThrows(ExecutionException::class.java) { answer.soon() }.cause
    assertEquals(NOT_FOUND, (e as NoServerException).problem.code)
    assertNull(record())
    assertFalse(file(".propel/${SessionRecord.FILE}").exists())
  }

  @Test
  fun `a second session that is refused leaves the record of the first`() {
    beginAndWatch()
    val before = record()
    val second = begin()
    second.thread.join(5_000)
    assertTrue(second.failure is CommandFailed)
    assertEquals(before, record())
    assertNotEquals(null, before?.server)
  }

  @Test
  fun `a record that cannot be written costs the session one warning`() {
    File(project, ".propel/${SessionRecord.FILE}/in-the-way").mkdirs()
    beginAndWatch()
    round(WATCHING) { save(body = 2) }
    assertEquals(1, timesSaid("Other commands get no answer from this session"))
  }

  @Test
  fun `a record that can neither be written nor emptied is not believed`() {
    beginAndSleep()
    val directory = file(".propel")
    val before = record()
    val places = listOf(directory, File(directory, SessionRecord.FILE))
    places.forEach { assertTrue(it.setWritable(false)) }
    try {
      assumeFalse(Files.isWritable(directory.toPath()), "nothing is forbidden to this user")
      save(body = 2)
      assertTrue("does not answer" in refusal { exec("list") }.problem.message)
      assertEquals(before, record(), "it still has the old one")
      assertFalse("exec list" in host.events)
      assertSaid("Other commands get no answer from this session")
    } finally {
      places.forEach { it.setWritable(true) }
    }
    save(body = 3)
    assertEquals(listOf("ins_1 ran list"), exec("list").lines, "it can be written again")
  }

  @Test
  fun `one that cannot be written takes the last one along`() {
    var isDiskFull = false
    val keeper =
        SessionRecord.Keeper(project, ui, port = 1) { target, write ->
          if (isDiskFull) throw IOException("No space left on device")
          replaceFile(target, write)
        }
    keeper.write(SessionRecord(server = "ins_1"))
    assertTrue(keeper.isTrue)
    isDiskFull = true
    repeat(2) { keeper.write(SessionRecord(working = true)) }
    assertFalse(keeper.isTrue)
    assertNull(record())
    assertEquals(1, timesSaid("No space left on device"))
    isDiskFull = false
    keeper.write(SessionRecord(server = "ins_2"))
    assertTrue(keeper.isTrue)
    assertEquals("ins_2", record()?.server)
  }

  private companion object {
    const val NOT_FOUND = PropelApiException.NOT_FOUND
  }
}
