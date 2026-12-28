package dev.propelmc.cli.session

import dev.propelmc.cli.testing.FakeCompanion
import dev.propelmc.cli.testing.SessionTestBase
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** What there is of the world when the server is suddenly gone. */
internal class RunningCopierTest : SessionTestBase() {

  override val limits =
      SessionLimits(
          connectMs = 2_000,
          readyMs = 2_000,
          capacityMs = 0,
          deployMs = 2_000,
          saveMs = 2_000,
          finalSaveMs = 1_000,
          shutdownMs = 10_000,
          watchMs = 20,
          copyEveryMs = 50,
      )

  private val house = "world/region/r.0.0.mca"

  private fun kept(): String? = file(".propel/dev-world/$house").takeIf(File::isFile)?.readText()

  @Test
  fun `the state is copied between two reloads, and nobody hears of it`() {
    beginAndWatch()
    val said = screen.writes.size

    serverWith(house, "a house")

    awaiting("copy") { kept() == "a house" }
    serverWith(house, "two houses")
    awaiting("another copy") { kept() == "two houses" }
    assertEquals(said, screen.writes.size)
    assertFalse("status saving" in host.events, "${host.events}")
  }

  @Test
  fun `a server that is lost costs no more than what came since the last copy`() {
    beginAndWatch()
    serverWith(house, "a house")
    awaiting("copy") { kept() == "a house" }

    round(WAITING) { host.live!!.end() }
    round(WATCHING) { save(1, "added") }

    assertEquals("a house", serverHas()[house])
  }

  @Test
  fun `a reload does not wait for a copy that has not begun to arrive`() {
    val isAsked = CountDownLatch(1)
    val goOn = CountDownLatch(1)
    host.behavior =
        FakeCompanion.Behavior(
            duringPull = {
              if (isAsked.count > 0) {
                isAsked.countDown()
                goOn.await(1, TimeUnit.SECONDS)
              }
            }
        )
    beginAndWatch()
    serverWith(house, "a house")
    assertTrue(isAsked.await(5, TimeUnit.SECONDS))

    round(WATCHING) {
      save(1, "added")
      goOn.countDown()
    }

    assertEquals("a house", serverHas()[house])
  }

  @Test
  fun `a copy that fails says nothing, and the reload saves it all`() {
    host.behavior = FakeCompanion.Behavior(pullProblem = "busy")
    beginAndWatch()
    serverWith(house, "a house")
    awaiting("copies") { host.events.count { it == "copy" } > 1 }
    assertNotSaid("busy")
  }
}
