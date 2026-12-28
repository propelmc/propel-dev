package dev.propelmc.cli.session

import dev.propelmc.cli.testing.FakeCompanion
import dev.propelmc.cli.testing.SessionTestBase
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** A server that is slow for want of memory, which nothing in its log says. */
internal class LittleMemoryTest : SessionTestBase() {

  @Test
  fun `a server without memory is named as the reason, once and where it costs something`() {
    val problem = "The server has next to no memory left"
    host.behavior = FakeCompanion.Behavior(freeMemoryMib = 5)
    val running = beginAndWatch()
    assertSaid(problem)
    val once = timesSaid(problem)
    round(WATCHING) { save(1, "added") }
    assertEquals(once, timesSaid(problem))

    host.behavior = FakeCompanion.Behavior(freeMemoryMib = 400)
    round(WATCHING) { save(1, "another") }
    host.behavior = FakeCompanion.Behavior(freeMemoryMib = 5, ignores = "pullDelta")
    round(WATCHING) { save(1, "third") }
    assertTrue(timesSaid(problem) > once)
    running.stop()
    assertSaid("It is short of memory. memory_mib under [vm]")
  }
}
