package dev.propelmc.cli.session

import dev.propelmc.cli.config.RequestedMode
import dev.propelmc.cli.propel.Features
import dev.propelmc.cli.testing.FakeCompanion
import dev.propelmc.cli.testing.FakePropelHost
import dev.propelmc.cli.testing.FakePropelHost.Problem
import dev.propelmc.cli.testing.SessionTestBase
import dev.propelmc.cli.testing.writeJar
import java.util.concurrent.CountDownLatch
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/**
 * A server from another snapshot takes the old one's place, with its address and its players, which
 * are Propel's to hand over. In a project with a plugin that is in the snapshot, `Lib`.
 */
internal class KeptAddressTest : SessionTestBase() {
  private val withLib = "plugins = [\"libs/Lib.jar\"]\n$RECIPE"
  private val moreMemory = "$withLib[vm]\nmemory_mib = 3072\n"

  /** Where players join the server that runs now, as Propel forwards it. */
  private val address
    get() = checkNotNull(host.live).gamePort.localPort

  private val upServers
    get() = host.servers.filter { it.isUp }

  @BeforeEach
  fun setUpLib() {
    lib("1")
    write("propel.toml", withLib)
  }

  private fun lib(version: String) =
      writeJar(file("libs/Lib.jar"), "plugin.yml" to "name: Lib\nversion: $version")

  /** What happened to the servers in the round of [act], from the last snapshot on. */
  private fun placesTaken(act: () -> Unit): List<String> {
    val events = eventsOf(act = act)
    return events
        .drop(events.indexOfLast { event -> SNAPSHOTS.any(event::startsWith) } + 1)
        .filter { event -> SERVERS.any(event::startsWith) }
        .map { it.substringBefore(" snp") }
  }

  private fun assertKept(act: () -> Unit) {
    val before = host.live!!
    val port = address
    val saidBefore = timesSaid(CUT)
    val events = placesTaken(act)
    assertEquals(listOf("metadata", "reset"), events.take(2))
    assertEquals(port, address)
    assertEquals(before.name, host.live!!.name)
    assertNotEquals(before.snapshot, host.live!!.snapshot)
    assertEquals(listOf(host.live), upServers, "nothing else is left")
    assertEquals(saidBefore, timesSaid(CUT))
  }

  @Test
  fun `a changed plugin, more memory and the way back keep the address`() {
    beginAndWatch()
    serverWith("world/region/r.0.0.mca", "a house")
    assertKept { lib("2") }
    assertKept { write("propel.toml", moreMemory) }
    assertKept { write("propel.toml", withLib) }
    assertSaid("Snapshot found")
    assertEquals("a house", serverHas()["world/region/r.0.0.mca"])
    assertTrue("reset" in eventsOf { save(1, "added") }, "which goes on from there")
  }

  @Test
  fun `so does a snapshot that is built as a whole`() {
    host.likeGvisor()
    beginAndWatch()
    assertKept { lib("2") }
  }

  @Test
  fun `so does every change natively`() {
    write("build/libs/shop-1.0.jar", "a jar")
    beginAndWatch(RequestedMode.NATIVE)
    assertKept { save(1, "added") }
  }

  @Test
  fun `the new server hears of the world that it is for`() {
    beginAndWatch()
    assertKept {
      write("propel.toml", "$moreMemory\n[server.properties]\nlevel-name = \"arena\"\n")
    }
    val metadata = host.live!!.metadata!!
    assertEquals("arena", metadata.get("dev_world").asString)
    assertTrue(
        metadata.get("deploy_pending").asBoolean,
        "nobody gets in before the plugin is there",
    )
  }

  @Test
  fun `whom the new server turns away is said`() {
    beginAndWatch()
    host.cutOff = """{"players":1,"why":"the new server is another version"}"""
    assertKept { write("propel.toml", moreMemory) }
    assertSaid("the new server is another version")
  }

  // ── What goes wrong ─────────────────────────────────────────────────

  /** The session goes on with the server that the snapshot was made in, and says why once. */
  private fun assertSuccessorTaken(reason: String, last: List<String>, act: () -> Unit) {
    val old = host.live!!
    val events = placesTaken(act)
    assertEquals(last, events)
    assertFalse(old.isUp)
    val byId = "DELETE /v1/instances/${old.id}?"
    assertTrue(host.calls.any { it.startsWith(byId) }, "or Propel could still finish a reset of it")
    assertNotEquals(old.snapshot, host.live!!.snapshot)
    assertEquals(listOf(host.live), upServers)
    assertSaid("$CUT, as the new server could not take the old one's place: $reason")
    assertEquals("a house", serverHas()["world/region/r.0.0.mca"])
    // From there on it is as before.
    host.resetProblem = null
    host.startProblem = null
    host.behavior = FakeCompanion.Behavior()
    assertKept { lib("7") }
  }

  @Test
  fun `if Propel has no room for what the new one needs, the server that is there already is taken`() {
    beginAndWatch()
    serverWith("world/region/r.0.0.mca", "a house")
    host.resetProblem = Problem("capacity_exhausted", "no memory")
    val events = listOf("metadata", "kill", "metadata")
    assertSuccessorTaken("there is no room for both", events) { write("propel.toml", moreMemory) }
  }

  @Test
  fun `so it is if the new one does not start, for which the old one is gone`() {
    beginAndWatch()
    serverWith("world/region/r.0.0.mca", "a house")
    host.startProblem = Problem("restore_failed", "it did not answer")
    val events = listOf("metadata", "reset", "metadata")
    assertSuccessorTaken("it did not answer", events) { write("propel.toml", moreMemory) }
  }

  @Test
  fun `and if its companion does not answer`() {
    beginAndWatch()
    serverWith("world/region/r.0.0.mca", "a house")
    host.checkpointAnswerGate = CountDownLatch(1)
    val events = listOf("metadata", "reset", "kill", "metadata")
    assertSuccessorTaken("Propel does not forward the companion's port", events) {
      write("propel.toml", moreMemory)
      awaiting("checkpoint") { host.events.any { it.startsWith("checkpoint") } }
      host.behavior = FakeCompanion.Behavior(hidesCompanionPort = true)
      host.checkpointAnswerGate.countDown()
    }
  }

  @Test
  fun `without such a server, one is restored`() {
    host.likeGvisor()
    beginAndWatch()
    host.resetProblem = Problem("in_use", "port 8123 is taken")
    assertEquals(listOf("metadata", "kill", "spawn"), placesTaken { lib("2") })
    assertSaid("$CUT, as the new server could not take the old one's place: port 8123 is taken")
  }

  @Test
  fun `if that does not start either, the next change begins anew`() {
    host.likeGvisor()
    beginAndWatch()
    val problem = Problem("restore_failed", "it did not answer")
    host.startProblem = problem
    host.spawnProblem = problem
    eventsOf(WAITING) { lib("2") }
    assertEquals(emptyList<FakePropelHost.Server>(), upServers)
    host.startProblem = null
    host.spawnProblem = null
    assertEquals(listOf("spawn"), placesTaken { save(1, "added") })
    assertNotSaid("stopped unexpectedly")
  }

  @Test
  fun `an older Propel is asked for nothing that it does not know`() {
    host.features -= Features.RESET_SNAPSHOT
    beginAndWatch()
    assertEquals(listOf("kill", "metadata"), placesTaken { lib("2") })
    assertEquals(1, upServers.size)
    assertNotSaid(CUT)
    assertTrue(host.calls.none { it.endsWith("/reset") })
  }

  @Test
  fun `an end in the middle of it leaves no server behind`() {
    val session = beginAndWatch()
    host.resetAnswerGate = CountDownLatch(1)
    write("propel.toml", moreMemory)
    awaiting("reset") { host.events.any { it.startsWith("reset") } }
    assertEquals(2, upServers.size, "the one that the snapshot was made in still waits")
    session.stop()
    assertNull(host.live)
    assertNotSaid(CUT)
  }

  private companion object {
    const val CUT = "Players have to join again"
    val SNAPSHOTS = listOf("built", "found", "checkpoint")
    val SERVERS = listOf("metadata", "reset", "kill", "spawn")
  }
}
