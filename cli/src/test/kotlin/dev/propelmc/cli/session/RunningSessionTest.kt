package dev.propelmc.cli.session

import dev.propelmc.cli.testing.FakeCompanion
import dev.propelmc.cli.testing.FakePropelHost
import dev.propelmc.cli.testing.SessionTestBase
import dev.propelmc.cli.testing.freePort
import dev.propelmc.cli.testing.loopbackServer
import dev.propelmc.cli.util.TimeLimit
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout

/** What other commands ask of a session, and have it do. */
@Timeout(30) // They wait for the session however long that takes, and so would a broken one.
internal class RunningSessionTest : SessionTestBase() {

  private val other by lazy { RunningSession(project) }

  private fun refusal(act: () -> Unit) = assertThrows(NoServerException::class.java, act)

  private fun requests() = file(".propel").list().orEmpty().filter { SessionRequest.of(it) != null }

  private fun takeStop() =
      assertEquals(
          listOf(SessionRequest.STOP),
          SessionRequest.takeAll(project).onEach { it.close() }.map { it.request },
      )

  /** The program ends once its session has. */
  private fun <T> meanwhile(ask: RunningSession.() -> T): CompletableFuture<T> =
      CompletableFuture.supplyAsync {
        other.ask()
      }

  private fun <T> CompletableFuture<T>.soon(): T = get(10, TimeUnit.SECONDS)

  @Test
  fun `it says where to join, and which process it is`() {
    write("propel.toml", "$RECIPE\n[network]\nports = [8110]\n")
    val port = freePort()
    beginAndWatch(port = port)
    val session = other.now()
    assertFalse(session.working)
    assertNull(session.trouble)
    assertEquals(host.live?.id, session.server)
    assertEquals("127.0.0.1:$port", session.address)
    assertEquals(listOf(8110), session.ports?.map { it.number })
    assertEquals(ProcessHandle.current().pid(), session.pid)
  }

  @Test
  fun `a reload takes a fresh server though nothing has changed`() {
    beginAndWatch()
    val before = host.live?.id
    val after = other.reload()
    assertNotEquals(before, after.server)
    assertEquals(host.live?.id, after.server)
    assertNull(after.ports, "the project names none")
    assertSaid("Reloading on a fresh server")
    assertEquals(emptyList<String>(), requests())
  }

  @Test
  fun `a reload that comes to nothing says why`() {
    beginAndWatch()
    gradle.compiles = false
    val problem = refusal { other.reload() }.problem
    assertEquals("build_failed", problem.code)
    // The next one starts afresh.
    gradle.compiles = true
    assertNull(other.reload().trouble)
  }

  @Test
  fun `where the plugin does not run there is nothing to join`() {
    write("propel.toml", "$RECIPE\n[network]\nports = [8110]\n")
    beginAndWatch()
    host.behavior = FakeCompanion.Behavior(loadProblem = "no shop today")
    assertEquals("plugin_failed", refusal { other.reload() }.problem.code)
    val session = other.now()
    assertEquals(
        SessionRecord(problem = session.problem, port = session.port, pid = session.pid),
        session.copy(options = null, pidSince = null),
    )
  }

  /** Its data is in the server and here, and so is that of Trains, which it builds on. */
  private fun beginWithData() {
    host.behavior = FakeCompanion.Behavior(dependencies = listOf("Trains"))
    beginAndWatch()
    for (path in listOf(HOUSE, SHOP, TRAIN)) serverWith(path, "kept")
  }

  @Test
  fun `a reload with new data keeps the world, and one with a new world keeps nothing`() {
    beginWithData()
    other.reload(SessionRequest.FRESH_DATA)
    assertEquals(setOf(HOUSE, SHOP), stateOf() intersect setOf(HOUSE, SHOP, TRAIN))
    serverWith(TRAIN, "another train")
    other.reload()
    assertEquals(setOf(HOUSE, SHOP, TRAIN), stateOf() intersect setOf(HOUSE, SHOP, TRAIN))
    other.reload(SessionRequest.FRESH_WORLD)
    assertEquals(emptySet<String>(), stateOf() intersect setOf(HOUSE, SHOP, TRAIN))
    assertEquals(emptyList<String>(), requests())
  }

  @Test
  fun `of several reloads at once, the one that takes the most away is not lost`() {
    beginWithData()
    val kinds = listOf(SessionRequest.FRESH_WORLD, SessionRequest.RELOAD, SessionRequest.FRESH_DATA)
    val answers = (kinds + kinds).map { meanwhile { reload(it) } }
    for (answer in answers) {
      assertNull(answer.soon().trouble)
      assertNull(answer.soon().kept)
    }
    assertSaid("Starting the world over")
    assertEquals(emptySet<String>(), stateOf() intersect setOf(HOUSE, SHOP, TRAIN))
    assertEquals(emptyList<String>(), requests())
  }

  @Test
  fun `a new world that does not build deletes nothing, and says so`() {
    beginWithData()
    gradle.compiles = false
    for ((request, what) in
        listOf(SessionRequest.FRESH_WORLD to "world", SessionRequest.FRESH_DATA to "data")) {
      val refusal = refusal { other.reload(request) }
      assertEquals("build_failed", refusal.problem.code)
      val said = "The $what was kept: ask again once that is put right"
      assertTrue(refusal.hint.endsWith("ago. $said"), refusal.hint)
      assertEquals(what, other.now().kept)
    }
    gradle.compiles = true
    assertNull(other.reload().kept)
    assertEquals(setOf(HOUSE, SHOP, TRAIN), stateOf() intersect setOf(HOUSE, SHOP, TRAIN))
  }

  /** It would otherwise be gone with a later save, when nobody thinks of it any more. */
  @Test
  fun `a new world that does not build deletes nothing later, either, where no server runs`() {
    beginWithData()
    other.reload()
    round(WAITING) { host.live!!.end() }
    gradle.compiles = false
    val refusal = refusal { other.reload(SessionRequest.FRESH_WORLD) }
    assertEquals(
        "The next save starts another server. " +
            "The world was kept: ask again once that is put right",
        refusal.hint,
    )
    gradle.compiles = true
    round(WATCHING) { save(1, "fixed") }
    assertEquals(setOf(HOUSE, SHOP, TRAIN), stateOf() intersect setOf(HOUSE, SHOP, TRAIN))
  }

  // ── For as long as somebody waits ───────────────────────────────────

  /** Has the session take whatever there is. */
  private fun look() {
    val port = checkNotNull(SessionRecord.read(project)?.port)
    assertEquals(LookRequests.Answer.LOOKED, LookRequests.ask(port, 1_000))
  }

  @Test
  fun `whoever breaks it off during the build keeps the world`() {
    beginWithData()
    val before = host.live?.id
    val gate = CountDownLatch(1)
    gradle.duringBuild = { gate.await() }
    val request = SessionRequest.FRESH_WORLD.leave(project)
    look()
    assertTrue(request.isTaken)
    request.close()
    gate.countDown()
    val session = other.ready()
    assertNotEquals(before, session.server)
    assertEquals("world", session.kept)
    assertSaid("The world was kept, as nobody waited any more")
    assertEquals(setOf(HOUSE, SHOP, TRAIN), stateOf() intersect setOf(HOUSE, SHOP, TRAIN))
    assertNull(other.reload().kept)
  }

  @Test
  fun `one whose time is over has said that it goes on`() {
    beginWithData()
    val gate = CountDownLatch(1)
    gradle.duringBuild = { gate.await() }
    val refusal = refusal { other.reload(SessionRequest.FRESH_WORLD, TimeLimit(300)) }
    assertEquals("timeout", refusal.problem.code)
    gate.countDown()
    assertNull(other.ready().kept)
    assertEquals(emptySet<String>(), stateOf() intersect setOf(HOUSE, SHOP, TRAIN))
  }

  /** The save that puts it right may be faster than the build that fails. */
  @Test
  fun `whoever is still waiting gets the new world with the next build`() {
    beginWithData()
    gradle.compiles = false
    val gate = CountDownLatch(1)
    gradle.duringBuild = { gate.await() }
    val answer = meanwhile { reload(SessionRequest.FRESH_WORLD) }
    awaiting("the build") { gradle.calls.count { it == "metadataFast" } == 2 }
    gradle.duringBuild = { gradle.compiles = true }
    save(2)
    look()
    gate.countDown()
    assertNull(answer.soon().trouble)
    assertSaid("Build failed")
    assertEquals(emptySet<String>(), stateOf() intersect setOf(HOUSE, SHOP, TRAIN))
  }

  /** No time tells: a clock may jump, and a session may be suspended for as long as it likes. */
  @Test
  fun `what nobody waits for counts for nothing, whatever its time`() {
    beginWithData()
    val now = System.currentTimeMillis()
    val old = SessionRequest.FRESH_WORLD.leave(project)
    val day = 86_400_000L
    for (time in listOf(now, now - day, now + day)) {
      write(".propel/session.fresh-world.$time", "").setLastModified(time)
      write(".propel/session.stop.$time", "").setLastModified(time)
    }
    old.close()
    assertNull(other.now().kept)
    assertEquals(emptyList<String>(), requests())
    assertNotSaid("Starting the world over")
    assertTrue(SessionLock.isHeld(project))

    val waiting = SessionRequest.FRESH_WORLD.leave(project)
    file(".propel")
        .listFiles()
        .orEmpty()
        .single { SessionRequest.of(it.name) != null }
        .let { assertTrue(it.setLastModified(now - day)) }
    assertNull(other.ready().kept)
    waiting.close()
    assertEquals(emptySet<String>(), stateOf() intersect setOf(HOUSE, SHOP, TRAIN))
  }

  @Test
  fun `one that cannot be read keeps nobody else waiting`() {
    beginAndWatch()
    write(".propel/session.reload.odd/file", "")
    assertEquals(host.live?.id, other.now().server)
    assertNull(other.reload().trouble)
  }

  /** As one of an older version, whose answer is not to be taken for a yes. */
  @Test
  fun `one that does not know what it is asked for has not done it`() {
    val lock = checkNotNull(SessionLock.take(project))
    LookRequests { true }
        .use {
          it.start()
          SessionRecord.Keeper(project, ui, it.port).write(SessionRecord(server = "x"))
          val refusal = refusal { other.reload(SessionRequest.FRESH_WORLD) }
          assertTrue("does not answer" in refusal.problem.message, refusal.problem.message)
        }
    lock.close()
    assertEquals(emptyList<String>(), requests())
  }

  // ── How long it takes, and what it was started with ─────────────────

  @Test
  fun `after a while it says what it is still at, and goes on`() {
    host.buildGate = CountDownLatch(1)
    begin()
    awaiting("a snapshot") { SessionRecord.read(project)?.doing == "Preparing the snapshot" }
    for (ask in
        listOf<() -> Unit>(
            { other.ready(TimeLimit(300)) },
            { other.reload(limit = TimeLimit(300)) },
        )) {
      val began = System.nanoTime()
      val refusal = refusal(ask)
      assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - began) in 300..3_000)
      assertEquals("timeout", refusal.problem.code)
      assertEquals("Still working after 300ms: Preparing the snapshot", refusal.problem.message)
      assertTrue(refusal.session?.working == true)
    }
    // A save meanwhile doesn't make it forget that.
    save(1, "added")
    assertEquals("Preparing the snapshot", other.now().doing)
    host.buildGate.countDown()
    val session = other.ready(TimeLimit(20_000))
    assertEquals(host.live?.id, session.server)
    assertNull(session.doing)
    assertSaid("Reloading on a fresh server")
  }

  @Test
  fun `it says what it was started with, and of the start only until that is over`() {
    host.buildGate = CountDownLatch(1)
    val port = freePort()
    begin(freshWorld = true, port = port, instant = false, layered = false, refreshBase = true)
    awaiting("a session") { SessionRecord.read(project) != null }
    val always =
        mapOf(
            "--port" to "$port",
            "--mode" to "auto",
            "--debounce" to "0s",
            "--no-instant" to "",
            "--no-layers" to "",
        )
    assertEquals(always + mapOf("--fresh-world" to "", "--refresh" to ""), other.now().options)
    host.buildGate.countDown()
    assertEquals(always, other.ready().options)
    save(1, "added")
    assertEquals(always, other.now().options)
  }

  @Test
  fun `a stop ends it as Ctrl-C does, and returns once that is done`() {
    beginAndWatch()
    val end = other.stop()
    assertTrue(end.isNew)
    assertNull(end.lostWorld)
    assertFalse(SessionLock.isHeld(project))
    assertNull(host.live)
    assertSaid("Ended by 'propel dev stop'")
    assertSaid("World saved")
    assertNull(SessionRecord.read(project))
    assertEquals(emptyList<String>(), requests())
  }

  @Test
  fun `a stop does not wait for a start or a reload to be over`() {
    host.buildGate = CountDownLatch(1)
    begin()
    awaiting("a session") { SessionRecord.read(project)?.working == true }
    assertNull(meanwhile { stop() }.soon().lostWorld)
    assertFalse(SessionLock.isHeld(project))
  }

  @Test
  fun `a stop says that the world could not be saved`() {
    host.behavior = FakeCompanion.Behavior(pullProblem = "no room")
    beginAndWatch()
    val problem = checkNotNull(other.stop().lostWorld)
    assertEquals("flush_failed", problem.code)
    assertTrue("no room" in problem.message, problem.message)
    // What is left of it is of a session that is over.
    assertEquals("not_found", refusal { other.now() }.problem.code)
    host.behavior = FakeCompanion.Behavior()
    beginAndWatch()
    assertNull(other.now().trouble)
  }

  /** The save has the next round begin, which then finds no server any more. */
  @Test
  fun `a stop says that the world is lost when a save had found the crash first`() {
    beginAndWatch()
    val gate = CountDownLatch(1)
    gradle.compiles = false
    gradle.duringBuild = { gate.await() }
    save(1, "added")
    look()
    awaiting("the build") { gradle.calls.count { it == "metadataFast" } == 2 }
    host.live!!.end()
    save(2, "added")
    look()
    gate.countDown()
    assertEquals("build_failed", other.atRest().problem?.code)
    assertSaid("The server has stopped unexpectedly")
    assertSaid("What changed in the world since the last reload is lost")
    assertNotSaid("The next save starts a new server") // As it does when nothing else is going on.
    assertEquals("flush_failed", other.stop().lostWorld?.code)
  }

  @Test
  fun `a stop says that the world is lost when the last server did not give it`() {
    host.behavior = FakeCompanion.Behavior(ignores = "pullDelta")
    beginAndWatch()
    host.resetProblem = FakePropelHost.Problem("internal", "no")
    round(WAITING) { save(1, "added") }
    assertNull(host.live)
    assertEquals("flush_failed", other.stop().lostWorld?.code)
    // The next one has all that there still is.
    host.resetProblem = null
    host.behavior = FakeCompanion.Behavior()
    beginAndWatch()
    round(WAITING) { host.live!!.end() }
    round(WATCHING) { save(2, "added") }
    host.resetProblem = FakePropelHost.Problem("internal", "no")
    round(WAITING) { save(3) }
    assertNull(host.live)
    assertNull(other.stop().lostWorld)
  }

  /** Two that stop it at once, or it ends by itself just then. */
  @Test
  fun `a stop that comes too late has nothing to do`() {
    for (left in listOf(null, SessionRecord(startProblem = RoundProblem("build_failed", "no")))) {
      val lock = checkNotNull(SessionLock.take(project))
      loopbackServer().use { server ->
        val keeper = SessionRecord.Keeper(project, ui, server.localPort)
        keeper.write(SessionRecord(server = "x"))
        val end = CompletableFuture.runAsync {
          server.accept().use {
            if (left == null) keeper.close() else keeper.write(left)
            lock.close()
          }
        }
        assertFalse(other.stop().isNew)
        end.soon()
      }
      assertEquals(emptyList<String>(), requests())
    }
  }

  @Test
  fun `without a session nothing is left for the next one`() {
    write(".propel/session.lock", "")
    for (ask in listOf<() -> Unit>({ other.now() }, { other.reload() })) {
      val refusal = refusal(ask)
      assertEquals("not_found", refusal.problem.code)
      assertEquals("Start one there with 'propel dev'", refusal.hint)
    }
    assertFalse(other.stop().isNew)
    assertEquals(emptyList<String>(), requests())
  }

  @Test
  fun `what was asked of a session that is gone is not for the next one`() {
    write(".propel/session.stop.1", "")
    write(".propel/session.reload.1", "")
    beginAndWatch()
    assertEquals(host.live?.id, other.now().server)
    assertEquals(emptyList<String>(), requests())
    assertNotSaid("Reloading on a fresh server")
    assertTrue(SessionLock.isHeld(project))
  }

  @Test
  fun `one that has ended before it could answer has done as it was asked`() {
    val lock = checkNotNull(SessionLock.take(project))
    loopbackServer().use { server ->
      SessionRecord.Keeper(project, ui, server.localPort).write(SessionRecord(server = "x"))
      val end = CompletableFuture.runAsync {
        server.accept().use {
          takeStop()
          // The next one has begun by the time that anybody looks.
          write(".propel/session.json", """{"working":true,"pid":1}""")
          lock.close()
        }
      }
      assertNull(other.stop().lostWorld)
      end.soon()
    }
  }

  @Test
  fun `one that fails as it is asked to end says what became of its world`() {
    val lost = RoundProblem("flush_failed", "The world could not be saved")
    for (world in listOf(null, lost)) {
      val lock = checkNotNull(SessionLock.take(project))
      loopbackServer().use { server ->
        val keeper = SessionRecord.Keeper(project, ui, server.localPort)
        keeper.write(SessionRecord(working = true))
        val end = CompletableFuture.runAsync {
          server.accept().use {
            takeStop()
            val failed = RoundProblem("build_failed", "no")
            keeper.write(SessionRecord(problem = world, startProblem = failed))
            lock.close()
          }
        }
        assertEquals(world, other.stop().lostWorld)
        end.soon()
      }
      val told = refusal { other.now() }.problem
      assertEquals("build_failed", told.code)
      assertEquals(listOfNotNull(world?.message), told.lines)
    }
  }

  @Test
  fun `one that is suspended is said so, and has nothing to do when it goes on`() {
    val lock = checkNotNull(SessionLock.take(project))
    loopbackServer().use { nobodyAccepts ->
      SessionRecord.Keeper(project, ui, nobodyAccepts.localPort).write(SessionRecord(server = "x"))
      val refusal = refusal { RunningSession(project, 100).stop() }
      assertTrue("does not answer" in refusal.problem.message)
      val pid = ProcessHandle.current().pid()
      assertTrue(
          Regex("or end it with '.* $pid'\\. What").containsMatchIn(refusal.hint),
          refusal.hint,
      )
      assertTrue("since the last reload is lost" in refusal.hint, refusal.hint)
    }
    lock.close()
    assertEquals(emptyList<String>(), requests())
  }

  /** Whoever does what the hint says would end a program that has nothing to do with it. */
  @Test
  fun `the process of one in a container is not named, as that may be anybody's here`() {
    val lock = checkNotNull(SessionLock.take(project))
    val own = ProcessHandle.current()
    val began = own.info().startInstant().get().toEpochMilli()
    val nobody = 4_194_305L // More than any system has.
    val others = listOf(own.pid() to began - 60_000, own.pid() to null, nobody to began)
    loopbackServer().use { nobodyAccepts ->
      for ((pid, since) in others) {
        val port = nobodyAccepts.localPort
        val json = """{"server":"x","port":$port,"pid":$pid,"pid_since":$since}"""
        write(".propel/session.json", json)
        val hint = refusal { RunningSession(project, 100).now() }.hint
        assertTrue("run in a container or on another machine" in hint, hint)
        assertTrue("since the last reload is lost" in hint, hint)
        assertFalse("$pid" in hint, hint)
      }
    }
    lock.close()
  }

  @Test
  fun `one that is suspended takes no more time than it is given`() {
    fun assertToldInTime(ask: (TimeLimit) -> Unit) {
      val began = System.nanoTime()
      val refusal = refusal { ask(TimeLimit(700)) }
      assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - began) in 700..3_000)
      assertEquals("timeout", refusal.problem.code)
      val said = "The 'propel dev' of this project did not answer within 700ms"
      assertEquals(said, refusal.problem.message)
    }
    val lock = checkNotNull(SessionLock.take(project))
    loopbackServer().use { nobodyAccepts ->
      SessionRecord.Keeper(project, ui, nobodyAccepts.localPort).write(SessionRecord(server = "x"))
      assertToldInTime { other.ready(it) }
      assertToldInTime { other.reload(limit = it) }
      file(".propel/session.json").delete() // Nor does one that has yet to say anything.
      assertToldInTime { other.ready(it) }
      assertToldInTime { other.reload(limit = it) }
    }
    lock.close()
    assertEquals(emptyList<String>(), requests())
  }

  /** Anybody on this machine can reach it, and any page in a browser. */
  @Test
  fun `its port alone has it do nothing but look`() {
    beginAndWatch()
    val port = checkNotNull(SessionRecord.read(project)?.port)
    host.events.clear()
    repeat(3) { assertEquals(LookRequests.Answer.LOOKED, LookRequests.ask(port, 1_000)) }
    assertEquals(emptyList<String>(), host.events)
    assertTrue(SessionLock.isHeld(project))
  }

  private companion object {
    const val HOUSE = "world/region/r.0.0.mca"
    const val SHOP = "plugins/Shop/data.yml"
    const val TRAIN = "plugins/Trains/trains.yml"
  }
}
