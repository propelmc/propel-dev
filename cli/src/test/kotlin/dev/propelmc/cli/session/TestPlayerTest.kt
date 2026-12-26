package dev.propelmc.cli.session

import dev.propelmc.cli.propel.PropelClient
import dev.propelmc.cli.testing.FakePropelDaemon
import dev.propelmc.cli.testing.FakePropelDaemon.Companion.fixture
import dev.propelmc.cli.testing.FakePropelDaemon.Companion.json
import dev.propelmc.cli.testing.SessionTestBase
import dev.propelmc.cli.testing.writeJar
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/** What is said of a snapshot that Propel could log no test player in for. */
internal class TestPlayerTest : SessionTestBase() {

  private val layered = "plugins = [\"libs/Carts.jar\"]\n\n$RECIPE"

  @BeforeEach
  fun `no test player can log in`() {
    write("propel.toml", layered)
    writeJar(file("libs/Carts.jar"), "plugin.yml" to "name: Carts")
    host.joinProblem = PROBLEM
  }

  @Test
  fun `each session says it once, also of the layers that were there already`() {
    val session = beginAndWatch()
    assertSaid("$LOCKED_OUT: $PROBLEM")
    assertSaid("'propel dev --refresh' tries it again")
    assertSaid("set 'warmup_join = false' under [snapshot] in propel.toml")
    val once = timesSaid(PROBLEM)
    round(WATCHING) { writeJar(file("libs/Carts.jar"), "plugin.yml" to "name: Carts\n#2") }
    assertTrue("checkpoint snp_3" in host.events, "another snapshot, for the same reason")
    assertEquals(once, timesSaid(PROBLEM))

    session.stop()
    val events = eventsOf { begin() }
    assertTrue("spawn snp_3" in events && events.none { it.startsWith("built") }, "$events")
    assertTrue(timesSaid(PROBLEM) > once)
  }

  @Test
  fun `another reason is said as well`() {
    beginAndWatch()
    host.joinProblem = "Full"
    round(WATCHING) { write("propel.toml", "$layered\n[server.properties]\nmotd = \"x\"\n") }
    assertSaid("$LOCKED_OUT: Full")
  }

  @Test
  fun `it is also said when the server starts before the build is done`() {
    beginAndWatch().stop()
    val once = timesSaid(PROBLEM)
    leaveBuildOf(checkNotNull(gradle.nextMetadataFast))
    gradle.duringBuild = { awaiting("early server") { "spawn snp_2" in host.events } }
    round(WATCHING) { begin() }
    assertTrue(timesSaid(PROBLEM) > once)
  }

  // ── Another try ─────────────────────────────────────────────────────

  @Test
  fun `a refresh has a player log in for the snapshot that Propel has without one`() {
    beginAndWatch().stop()
    host.joinProblem = null
    val once = timesSaid(PROBLEM)
    assertEquals(listOf("found snp_1", "built snp_3"), madeInSession(isRefresh = true))
    assertTrue("spawn snp_3" in host.events, "the project's layer is on that: ${host.events}")
    assertEquals(once, timesSaid(PROBLEM))

    // And with that one, everybody is content.
    assertEquals(listOf<String>(), madeInSession(isRefresh = false))
    assertEquals(listOf("found snp_3"), madeInSession(isRefresh = true))
  }

  @Test
  fun `a refresh asks no second time for one that was just built`() {
    assertEquals(listOf("built snp_1"), madeInSession(isRefresh = true))
  }

  @Test
  fun `a refresh has it tried where Propel did not, as it had failed before`() {
    host.joinReason = "failed_before"
    beginAndWatch().stop()
    assertSaid("No test player was in before the snapshot was taken, as none could log in earlier")
    write("propel.toml", "$layered\n[server.properties]\nmotd = \"x\"\n")
    assertEquals(listOf("built snp_3", "built snp_4"), madeInSession(isRefresh = true))
    assertSaid("$LOCKED_OUT: $PROBLEM")
  }

  /** What Propel was asked to build in a session, and came to. */
  private fun madeInSession(isRefresh: Boolean): List<String> {
    host.events.clear()
    round(WATCHING) { begin(refreshBase = isRefresh) }.stop()
    return host.events.filter { it.startsWith("built ") || it.startsWith("found ") }
  }

  // ── The text ────────────────────────────────────────────────────────

  @Test
  fun `it says what went wrong, and nothing of Propel's own commands`() {
    val said = checkNotNull(warningOf(fixture("snapshot-no-join.json")))
    assertTrue(said.startsWith(LOCKED_OUT), said)
    assertTrue(
        said.endsWith(": disconnected during login: multiplayer.disconnect.server_full"),
        said,
    )
    assertFalse("--force" in said || "boot.log" in said, said)
    assertNull(warningOf(fixture("snapshot.json")))
  }

  @Test
  fun `the server's words cannot do anything to the terminal, and new reasons are failures`() {
    fun of(join: String) = warningOf("""{"id":"snp_1","warmup_join":$join}""")
    assertEquals(
        "$LOCKED_OUT: [31mNo\u00e9",
        of("""{"reason":"new","detail":"\u001b[31mN\u0007o\n\u009b\u00e9"}"""),
    )
    assertEquals(LOCKED_OUT, of("""{"reason":"failed"}"""))
    assertNull(of("""{"required":true}"""))
  }

  private fun warningOf(snapshot: String) =
      FakePropelDaemon.tcp { json(snapshot) }
          .use { daemon ->
            PropelClient(daemon.target, token = null).use { it.getSnapshot("snp_1") }
          }!!
          .joinWarning

  private companion object {
    const val PROBLEM = "Members only"
    const val LOCKED_OUT =
        "No test player could log in before the snapshot was taken, so the first player on each " +
            "server waits longer"
  }
}
