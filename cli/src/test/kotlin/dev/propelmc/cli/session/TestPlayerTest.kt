package dev.propelmc.cli.session

import dev.propelmc.cli.propel.PropelClient
import dev.propelmc.cli.testing.FakePropelDaemon
import dev.propelmc.cli.testing.FakePropelDaemon.Companion.fixture
import dev.propelmc.cli.testing.FakePropelDaemon.Companion.json
import dev.propelmc.cli.testing.SessionTestBase
import dev.propelmc.cli.testing.writeJar
import org.junit.jupiter.api.Assertions.assertEquals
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
    assertSaid("Snapshot made without a test player: $PROBLEM")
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
    assertSaid("Snapshot made without a test player: Full")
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

  @Test
  fun `the text is Propel's, with the reason and what to do`() {
    fun warningOf(snapshot: String) =
        FakePropelDaemon.tcp { json(fixture(snapshot)) }
            .use { daemon ->
              PropelClient(daemon.target, token = null).use { it.getSnapshot("snp_1") }
            }!!
            .joinWarning
    val said = checkNotNull(warningOf("snapshot-no-join.json"))
    assertTrue(said.startsWith("Snapshot made without a test player: the warmup join failed"), said)
    assertTrue("requires you to connect with Velocity" in said, said)
    assertTrue("`warmup_join = false`" in said, said)
    assertNull(warningOf("snapshot.json"))
  }

  private companion object {
    const val PROBLEM = "the warmup join failed: Members only"
  }
}
