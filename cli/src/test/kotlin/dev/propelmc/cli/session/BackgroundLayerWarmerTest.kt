package dev.propelmc.cli.session

import dev.propelmc.cli.propel.BuildProgress
import dev.propelmc.cli.propel.CreateSnapshotRequest
import dev.propelmc.cli.propel.PropelApiException
import dev.propelmc.cli.propel.PropelUnreachableException
import dev.propelmc.cli.server.SnapshotOrder
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class BackgroundLayerWarmerTest {

  private val started = CopyOnWriteArrayList<SnapshotOrder>()
  private val threads = CopyOnWriteArrayList<Thread>()

  private fun warmer(roomMs: Long = 0, work: () -> Unit = {}) = telling(roomMs) { work() }

  private fun telling(roomMs: Long = 0, work: (onProgress: (BuildProgress) -> Unit) -> Unit) =
      BackgroundLayerWarmer(roomMs) { order, onProgress ->
        threads += Thread.currentThread()
        started += order
        work(onProgress)
      }

  private fun order(recipe: String) =
      SnapshotOrder(CreateSnapshotRequest(recipe), emptyList(), "dev-0")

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
    val (a, b) = order("a") to order("b")
    for ((order, count) in listOf(a to 1, a to 1, b to 2, b to 2)) {
      warmer.begin(order)
      awaitStart(count)
      awaitEnd()
    }
    assertEquals(listOf(a, b), started)
    assertTrue(threads.all { it.isDaemon && it.name == BackgroundLayerWarmer.THREAD })
  }

  @Test
  fun `what somebody has found gone since is made again`() {
    val warmer = warmer()
    for (count in 1..2) {
      warmer.begin(order("a")) // Another order, though for the same.
      awaitStart(count)
      awaitEnd()
    }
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
    val order = order("a")
    warmer.begin(order)
    awaitStart()
    warmer.cancel()
    warmer.begin(order)
    Thread.sleep(20)
    assertEquals(1, started.size)
  }

  // ── For whoever needs it now ────────────────────────────────────────

  @Test
  fun `whoever needs that very one waits for it, and hears how it goes`() {
    val steps = listOf("before", "boot", "snapshot").map { BuildProgress(it, "") }
    val gate = CountDownLatch(1)
    val warmer = telling { tell ->
      tell(steps[0]) // Nobody waits yet.
      gate.await()
      steps.drop(1).forEach(tell)
    }
    val heard = CopyOnWriteArrayList<BuildProgress>()
    warmer.makeWayFor(order("a"), heard::add) // There is none yet.
    warmer.begin(order("a"))
    awaitStart()
    val waiter = Thread.currentThread()
    thread {
      while (waiter.state != Thread.State.WAITING) Thread.sleep(1)
      gate.countDown()
    }
    warmer.makeWayFor(order("a"), heard::add)
    assertFalse(threads.single().isAlive)
    assertEquals(steps.drop(1), heard)
    warmer.onceThereIsRoom { assertFalse(it, "nothing was cancelled") }
  }

  @Test
  fun `for anybody else it ends`() {
    for (needed in listOf(order("b"), null)) {
      val warmer = warmer(PATIENCE_MS) { CountDownLatch(1).await() }
      warmer.begin(order("a"))
      awaitStart()
      warmer.makeWayFor(needed) {}
      assertTrue(threads.none { it.isAlive })
      warmer.onceThereIsRoom { assertTrue(it) }
    }
  }

  @Test
  fun `whoever waits can still be interrupted`() {
    val warmer = warmer { CountDownLatch(1).await() }
    warmer.begin(order("a"))
    awaitStart()
    Thread.currentThread().interrupt()
    assertThrows(InterruptedException::class.java) { warmer.makeWayFor(order("a")) {} }
    warmer.cancel()
    assertFalse(threads.single().isAlive)
  }

  // ── The room that it had ────────────────────────────────────────────

  private fun full() = PropelApiException(503, PropelApiException.CAPACITY_EXHAUSTED, "no memory")

  private fun cancelled(roomMs: Long) =
      warmer(roomMs) { CountDownLatch(1).await() }
          .apply {
            begin(order("a"))
            awaitStart()
            cancel()
          }

  @Test
  fun `the room of one that was cancelled is asked for until it is back`() {
    val due = mutableListOf<Boolean>()
    val answer =
        cancelled(PATIENCE_MS).onceThereIsRoom {
          due += it
          if (due.size < 3) throw full()
          "a server"
        }
    assertEquals("a server", answer)
    assertEquals(listOf(true, true, true), due)
  }

  @Test
  fun `also where the call itself has cancelled it`() {
    val warmer = warmer(PATIENCE_MS) { CountDownLatch(1).await() }
    warmer.begin(order("a"))
    awaitStart()
    val due = mutableListOf<Boolean>()
    warmer.onceThereIsRoom {
      due += it
      warmer.makeWayFor(null) {}
      if (due.size < 3) throw full()
    }
    assertEquals(listOf(false, true, true), due)
  }

  @Test
  fun `but not for ever, and not where there was none`() {
    val warmer = cancelled(roomMs = 1)
    val due = mutableListOf<Boolean>()
    assertThrows(PropelApiException::class.java) {
      warmer.onceThereIsRoom {
        due += it
        throw full()
      }
    }
    assertEquals(false, due.last())
    due.clear()
    assertThrows(PropelApiException::class.java) {
      warmer(PATIENCE_MS)
          .apply { cancel() }
          .onceThereIsRoom {
            due += it
            throw full()
          }
    }
    assertEquals(listOf(false), due)
  }

  @Test
  fun `anything else that goes wrong is told at once`() {
    val warmer = cancelled(PATIENCE_MS)
    var calls = 0
    assertThrows(PropelApiException::class.java) {
      warmer.onceThereIsRoom {
        calls++
        throw PropelApiException(409, "boot_failed", "it did not start")
      }
    }
    assertEquals(1, calls)
  }

  @Test
  fun `it is wanted unless somebody says no`() {
    assertTrue(BackgroundLayerWarmer.isWanted({ null }))
    assertTrue(BackgroundLayerWarmer.isWanted(mapOf("PROPEL_DEV_SMART_COLD" to "1")::get))
    assertFalse(BackgroundLayerWarmer.isWanted(mapOf("PROPEL_DEV_SMART_COLD" to "0")::get))
  }

  private companion object {
    const val PATIENCE_MS = 5_000L
  }
}
