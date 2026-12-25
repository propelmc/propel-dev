package dev.propelmc.cli.session

import dev.propelmc.cli.config.RequestedMode
import dev.propelmc.cli.propel.Features
import dev.propelmc.cli.propel.SpawnRequest
import dev.propelmc.cli.testing.FakeCompanion
import dev.propelmc.cli.testing.FakePropelHost.Problem
import dev.propelmc.cli.testing.SessionTestBase
import java.io.File
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** What a session has Propel keep, remove and make again, and what it makes room for. */
internal class ServerHostTest : SessionTestBase() {

  private fun jar(text: String = "a jar") = write("build/libs/shop-1.0.jar", text)

  // ── Whose they are ──────────────────────────────────────────────────

  @Test
  fun `a runtime that knows no owners is asked for none`() {
    host.features -= Features.OWNER
    beginAndWatch()
    assertTrue(host.spawnRequests.none { it.has("owner") }, "${host.spawnRequests}")
  }

  @Test
  fun `a server is named after its project, as far as Propel takes that for a name`() {
    fun nameIn(directory: String) = ServerHost.nameOf(File(project, directory))
    val digits = "dev-[0-9a-f]{12}"
    assertTrue(Regex("$digits-shop").matches(nameIn("shop")), nameIn("shop"))
    assertTrue(nameIn("one/shop") != nameIn("two/shop"))
    assertTrue(
        Regex("$digits-my-shop-2.0").matches(nameIn("My Shop (2.0)")),
        nameIn("My Shop (2.0)"),
    )
    assertTrue(Regex(digits).matches(nameIn("商店")), nameIn("商店"))
    val longest = nameIn("x".repeat(200)) + "-next"
    assertTrue(Regex("[a-z0-9][a-z0-9._-]{0,62}").matches(longest), longest)
  }

  // ── Snapshots that are no use any more ──────────────────────────────

  @Test
  fun `a snapshot that expired under its server is made again in the same round`() {
    beginAndWatch()
    serverWith("world/region/r.0.0.mca", "a house")
    host.expire("snp_1")
    val events = eventsOf { save(1, "added") }
    val order = listOf("pullDelta", "kill", "built snp_2", "spawn snp_2")
    assertEquals(order, events.filter { it in order })
    assertEquals("a house", serverHas()["world/region/r.0.0.mca"])
  }

  @Test
  fun `and so is one that expired while there was no server`() {
    beginAndWatch()
    round(WAITING) { host.live!!.end() }
    host.expire("snp_1")
    val events = eventsOf { press('s') }
    assertTrue("spawn snp_2" in events, events.toString())
  }

  @Test
  fun `one that is no use as soon as it was made is not made forever`() {
    host.spawnProblem = Problem("snapshot_stale", "the host changed")
    round(WAITING) { begin() }
    assertSaid("the host changed")
    assertEquals(1, host.events.count { it.startsWith("built") })
  }

  // ── Connecting again ────────────────────────────────────────────────

  /** A spawn refused with [code] until Propel is connected to again, as `connect` would mend it. */
  private fun mendedByConnect(code: String) {
    host.spawnProblem = Problem(code, "refused")
    var connects = 0
    round(WATCHING) {
      begin(parallelStart = false) {
        if (connects++ > 0) host.spawnProblem = null
        host.client()
      }
    }
    assertEquals(2, connects)
    assertTrue(host.live!!.isUp)
  }

  @Test
  fun `a token that is refused has Propel connected to again`() = mendedByConnect("unauthorized")

  @Test fun `so has a daemon that goes down`() = mendedByConnect("daemon_unreachable")

  // ── Room ────────────────────────────────────────────────────────────

  @Test
  fun `a server that an earlier session left behind makes room for this one`() {
    val first = beginAndWatch(layered = false)
    host.killProblem = Problem("internal", "it will not go")
    first.stop()
    host.killProblem = null
    assertTrue(host.live!!.isUp)

    host.buildProblem = { Problem("capacity_exhausted", "no memory").takeIf { host.live != null } }
    val events = eventsOf { begin(layered = false) }
    val order = listOf("build failed", "kill", "found snp_1", "spawn snp_1")
    assertEquals(order, events.filter { it in order })
    assertNotSaid("beside the old server")
  }

  @Test
  fun `so do those of an older version, whose names had no title`() {
    val untitled = Regex("dev-[0-9a-f]{12}").find(ServerHost.nameOf(project))!!.value
    round(WATCHING) { begin() }
    val snapshot = host.live!!.snapshot
    running().stop()
    host.client().use { client ->
      for (name in listOf(untitled, "$untitled-next")) {
        client.spawnInstance(SpawnRequest(snapshot, name, null, 1_000, 0, replace = false))
      }
    }
    assertEquals(2, host.servers.count { it.isUp })

    host.events.clear()
    beginAndWatch()

    assertEquals(listOf("kill", "kill"), host.events.take(2), "before anything needs their room")
    assertEquals(
        listOf(ServerHost.nameOf(project)),
        host.servers.filter { it.isUp }.map { it.name },
    )
  }

  @Test
  fun `natively, the old server and its snapshot make room for the next`() {
    jar()
    beginAndWatch(RequestedMode.NATIVE)
    serverWith("world/region/r.0.0.mca", "a house")
    host.buildProblem = { Problem("capacity_exhausted", "no memory").takeIf { host.live != null } }
    val events = eventsOf { save(1, "added") }
    val order =
        listOf("pullDelta", "build failed", "kill", "removed snp_1", "built snp_2", "spawn snp_2")
    assertEquals(order, events.filter { it in order })
    assertTrue(project.walk().any { it.name == "r.0.0.mca" && it.readText() == "a house" })
  }

  // ── Which snapshots stay ────────────────────────────────────────────

  @Test
  fun `a snapshot that the next session can start from stays`() {
    beginAndWatch().stop()
    assertFalse(host.events.any { it.startsWith("removed") }, host.events.toString())
  }

  @Test
  fun `one that could not be removed is tried again at the end, without another word`() {
    jar()
    val running = beginAndWatch(RequestedMode.NATIVE)
    host.removeProblem = Problem("in_use", "somebody else runs it")
    round(WATCHING) { save(1, "added") }
    assertSaid("Could not remove a snapshot that is no longer needed: somebody else runs it")
    val complaints = { screen.raw.split("Could not remove a snapshot").size }
    val before = complaints()
    host.removeProblem = null
    running.stop()
    assertEquals(before, complaints())
    assertEquals(
        setOf("removed snp_1", "removed snp_2"),
        host.events.filter { it.startsWith("removed") }.toSet(),
    )
  }

  @Test
  fun `where the companion does not run, only what was replaced goes`() {
    jar()
    write("propel.toml", RECIPE.replace("paper", "folia"))
    val running = beginAndWatch()
    round(WATCHING) {
      jar("another jar")
      save(body = 2)
    }
    running.stop()
    assertEquals(
        listOf("removed snp_1"),
        host.events.filter { it.startsWith("removed") },
        "the next session starts from the last one",
    )
  }

  @Test
  fun `a snapshot that was there already is never the session's to remove`() {
    jar()
    write("propel.toml", RECIPE.replace("paper", "folia"))
    beginAndWatch().stop()
    beginAndWatch().let { second ->
      round(WATCHING) {
        jar("another jar")
        save(body = 2)
      }
      second.stop()
    }
    assertFalse("removed snp_1" in host.events, host.events.toString())
  }

  // ── Connections ─────────────────────────────────────────────────────

  @Test
  fun `a log that breaks off is followed again, and the server goes on`() {
    beginAndWatch()
    val server = host.live!!
    server.log("[12:00:00 INFO]: first")
    awaiting("log") { screen.writes.any { "first" in it } }
    host.dropConnections()
    server.log("[12:00:01 INFO]: second")
    awaiting("rest of the log") { screen.writes.any { "second" in it } }
    assertEquals(server, host.live)
    assertNotSaid("unexpectedly")
  }
}

/** An end that takes longer than anybody would wait for it. */
internal class SlowShutdownTest : SessionTestBase() {

  override val limits =
      SessionLimits(
          connectMs = 2_000,
          deployMs = 2_000,
          finalSaveMs = 3_000,
          shutdownMs = 200,
          lastKillMs = 2_000,
          watchMs = 50,
      )

  @Test
  fun `the server goes without a save when there is no time left for it`() {
    host.behavior = FakeCompanion.Behavior(ignores = "pullDelta")
    val running = beginAndWatch()
    val began = System.currentTimeMillis()
    running.session.stop()
    assertTrue(System.currentTimeMillis() - began < 2_000, "nobody waits for the save")
    assertNull(host.live)
  }

  @Test
  fun `whoever asks for the end again, as the program does on its way out, waits no second time`() {
    host.behavior = FakeCompanion.Behavior(ignores = "pullDelta")
    val running = beginAndWatch()
    host.live!!.let { host.immortal += listOf(it.id, it.name) }
    assertFalse(running.session.stop())
    val began = System.currentTimeMillis()
    assertFalse(running.session.stop())
    assertTrue(System.currentTimeMillis() - began < limits.shutdownMs)
    host.immortal.clear()
  }
}
