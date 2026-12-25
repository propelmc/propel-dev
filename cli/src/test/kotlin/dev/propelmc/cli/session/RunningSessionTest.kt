package dev.propelmc.cli.session

import dev.propelmc.cli.testing.FakeCompanion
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

  private fun requests() = file(".propel").list().orEmpty().filter { it in SessionRequest.FILES }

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
        session.copy(options = null),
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
    SessionRequest.RELOAD.leave(project)
    SessionRequest.FRESH_DATA.leave(project)
    val answers =
        listOf(SessionRequest.FRESH_WORLD, SessionRequest.RELOAD, SessionRequest.FRESH_DATA).map {
          meanwhile { reload(it) }
        }
    for (answer in answers) assertNull(answer.soon().trouble)
    assertSaid("Starting the world over")
    assertEquals(emptySet<String>(), stateOf() intersect setOf(HOUSE, SHOP, TRAIN))
    assertEquals(emptyList<String>(), requests())
  }

  @Test
  fun `a new world that does not build deletes nothing, and says so`() {
    beginWithData()
    gradle.compiles = false
    val refusal = refusal { other.reload(SessionRequest.FRESH_WORLD) }
    assertEquals("build_failed", refusal.problem.code)
    gradle.compiles = true
    other.reload()
    assertEquals(setOf(HOUSE, SHOP, TRAIN), stateOf() intersect setOf(HOUSE, SHOP, TRAIN))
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
    assertNull(other.stop())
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
    assertNull(meanwhile { stop() }.soon())
    assertFalse(SessionLock.isHeld(project))
  }

  @Test
  fun `a stop says that the world could not be saved`() {
    host.behavior = FakeCompanion.Behavior(pullProblem = "no room")
    beginAndWatch()
    val problem = checkNotNull(other.stop())
    assertEquals("flush_failed", problem.code)
    assertTrue("no room" in problem.message, problem.message)
    // What is left of it is of a session that is over.
    assertEquals("not_found", refusal { other.now() }.problem.code)
    host.behavior = FakeCompanion.Behavior()
    beginAndWatch()
    assertNull(other.now().trouble)
  }

  @Test
  fun `without a session nothing is left for the next one`() {
    write(".propel/session.lock", "")
    for (ask in listOf<() -> Unit>({ other.now() }, { other.reload() }, { other.stop() })) {
      val refusal = refusal(ask)
      assertEquals("not_found", refusal.problem.code)
      assertEquals("Start one there with 'propel dev'", refusal.hint)
    }
    assertEquals(emptyList<String>(), requests())
  }

  @Test
  fun `what was asked of a session that is gone is not for the next one`() {
    write(".propel/session.stop", "")
    write(".propel/session.reload", "")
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
          assertTrue(SessionRequest.STOP.take(project))
          // The next one has begun by the time that anybody looks.
          write(".propel/session.json", """{"working":true,"pid":1}""")
          lock.close()
        }
      }
      assertNull(other.stop())
      end.soon()
    }
  }

  @Test
  fun `one that fails as it is asked to end had no world to lose`() {
    val lock = checkNotNull(SessionLock.take(project))
    loopbackServer().use { server ->
      val keeper = SessionRecord.Keeper(project, ui, server.localPort)
      keeper.write(SessionRecord(working = true))
      val end = CompletableFuture.runAsync {
        server.accept().use {
          assertTrue(SessionRequest.STOP.take(project))
          keeper.write(SessionRecord(startProblem = RoundProblem("build_failed", "no")))
          lock.close()
        }
      }
      assertNull(other.stop())
      end.soon()
    }
  }

  @Test
  fun `one that is suspended is said so, and has nothing to do when it goes on`() {
    val lock = checkNotNull(SessionLock.take(project))
    loopbackServer().use { nobodyAccepts ->
      SessionRecord.Keeper(project, ui, nobodyAccepts.localPort).write(SessionRecord(server = "x"))
      val refusal = refusal { RunningSession(project, 100).stop() }
      assertTrue("does not answer" in refusal.problem.message)
      assertTrue("${ProcessHandle.current().pid()}" in refusal.hint, refusal.hint)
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
