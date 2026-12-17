package dev.propelmc.cli.session

import dev.propelmc.cli.propel.CreateSnapshotRequest
import dev.propelmc.cli.propel.PropelUnreachableException
import dev.propelmc.cli.server.SnapshotOrder
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class BackgroundLayerWarmerTest {

  private val started = CopyOnWriteArrayList<SnapshotOrder>()
  private val threads = CopyOnWriteArrayList<Thread>()

  private fun warmer(work: () -> Unit = {}) = BackgroundLayerWarmer {
    threads += Thread.currentThread()
    started += it
    work()
  }

  private fun order(recipe: String) = SnapshotOrder(CreateSnapshotRequest(recipe), emptyList())

  private fun awaitEnd() = threads.forEach { it.join(PATIENCE_MS) }

  private fun awaitStart(count: Int = 1) {
    val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(PATIENCE_MS)
    while (started.size < count) {
      check(System.nanoTime() < deadline) { "only ${started.size} started" }
      Thread.sleep(1)
    }
  }

  @Test
  fun `what is there is not made again, and something else is`() {
    val warmer = warmer()
    for (recipe in listOf("a", "a", "b", "a")) {
      warmer.begin(order(recipe))
      awaitStart()
      awaitEnd()
      Thread.sleep(5)
      awaitEnd()
    }
    assertEquals(2, started.size)
    assertTrue(threads.all { it.isDaemon && it.name == BackgroundLayerWarmer.THREAD })
  }

  @Test
  fun `what fails is not tried again, and nobody hears of it`() {
    val printed = ByteArrayOutputStream()
    val stderr = System.err
    System.setErr(PrintStream(printed))
    try {
      for (problem in listOf(PropelUnreachableException("gone"), OutOfMemoryError("no room"))) {
        started.clear()
        val warmer = warmer { throw problem }
        repeat(3) {
          warmer.begin(order("a"))
          awaitStart()
          awaitEnd()
        }
        assertEquals(1, started.size, "$problem")
      }
    } finally {
      System.setErr(stderr)
    }
    assertEquals("", printed.toString())
  }

  @Test
  fun `there is one at a time`() {
    val gate = CountDownLatch(1)
    val warmer = warmer { gate.await() }
    warmer.begin(order("a"))
    awaitStart()
    warmer.begin(order("b"))
    gate.countDown()
    awaitEnd()
    assertEquals(1, started.size)
    warmer.begin(order("b"))
    awaitStart(2)
    awaitEnd()
  }

  @Test
  fun `one that is cancelled has ended by then, and is tried again`() {
    val warmer = warmer { CountDownLatch(1).await() }
    warmer.cancel() // There is none yet.
    warmer.begin(order("a"))
    awaitStart()
    warmer.cancel()
    assertFalse(threads.single().isAlive)
    warmer.cancel()
    warmer.begin(order("a"))
    awaitStart(2)
    warmer.cancel()
    assertTrue(threads.none { it.isAlive })
  }

  @Test
  fun `one that was through when it was cancelled has done its work`() {
    val warmer = warmer {
      try {
        CountDownLatch(1).await()
      } catch (_: InterruptedException) {
        // The answer was there before that.
      }
    }
    warmer.begin(order("a"))
    awaitStart()
    warmer.cancel()
    warmer.begin(order("a"))
    Thread.sleep(20)
    assertEquals(1, started.size)
  }

  @Test
  fun `it is wanted unless somebody says no`() {
    assertTrue(BackgroundLayerWarmer.isWanted(emptyMap()))
    assertTrue(BackgroundLayerWarmer.isWanted(mapOf("PROPEL_DEV_SMART_COLD" to "1")))
    assertFalse(BackgroundLayerWarmer.isWanted(mapOf("PROPEL_DEV_SMART_COLD" to "0")))
  }

  private companion object {
    const val PATIENCE_MS = 5_000L
  }
}
