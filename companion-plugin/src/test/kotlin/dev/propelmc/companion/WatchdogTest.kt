package dev.propelmc.companion

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.spigotmc.WatchdogThread

class WatchdogTest {

  private val watchdog = Watchdog(javaClass.classLoader)

  @BeforeEach
  fun setUp() {
    WatchdogThread.hasStarted = true
    WatchdogThread.ticks.clear()
  }

  @AfterEach
  fun tearDown() {
    WatchdogThread.hasStarted = false
  }

  @Test
  fun `it looks away as long as the work lasts, and counts from its end on`() {
    watchdog.lookAwayFor { assertFalse(WatchdogThread.hasStarted) }

    assertTrue(WatchdogThread.hasStarted)
    assertEquals(listOf(true, false), WatchdogThread.ticks, "before it looks away, and after")
  }

  @Test
  fun `also when the work fails`() {
    assertThrows(IllegalStateException::class.java) { watchdog.lookAwayFor { error("made to") } }

    assertTrue(WatchdogThread.hasStarted)
  }

  @Test
  fun `it looks again when that takes too long, and has not forgotten since when`() {
    Watchdog(javaClass.classLoader, limitMs = 20).lookAwayFor {
      val end = System.nanoTime() + 5_000_000_000
      while (!WatchdogThread.hasStarted && System.nanoTime() < end) Thread.sleep(1)
      assertTrue(WatchdogThread.hasStarted)
      assertEquals(1, WatchdogThread.ticks.size)
    }
  }

  @Test
  fun `one that sleeps, as while a server starts, is left alone`() {
    WatchdogThread.hasStarted = false

    watchdog.lookAwayFor {}

    assertFalse(WatchdogThread.hasStarted)
    assertEquals(emptyList<Boolean>(), WatchdogThread.ticks)
  }

  @Test
  fun `without one, the work is done all the same`() {
    var isDone = false
    Watchdog(ClassLoader.getPlatformClassLoader()).lookAwayFor { isDone = true }
    assertTrue(isDone)
  }
}
