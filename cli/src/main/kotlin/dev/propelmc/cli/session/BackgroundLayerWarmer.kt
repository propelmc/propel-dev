package dev.propelmc.cli.session

import dev.propelmc.cli.propel.BuildProgress
import dev.propelmc.cli.propel.PropelApiException
import dev.propelmc.cli.server.SnapshotOrder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Has layer 0 made while the developer plays on a server that did without it, so that the next
 * snapshot can be made in layers. [warm] does it, on a thread of its own.
 *
 * Nobody hears of it, not even when it fails, and nobody waits for it but for whoever needs that
 * very layer 0. Whoever needs Propel for the session itself calls [makeWayFor] or [cancel] first,
 * and then does it [onceThereIsRoom]. Only what was cancelled is tried again.
 */
internal class BackgroundLayerWarmer(
    /** How long Propel may take to have the room of one that was cancelled back. */
    private val roomMs: Long,
    private val warm: (SnapshotOrder, onProgress: (BuildProgress) -> Unit) -> Unit,
) {
  private inner class Job(val order: SnapshotOrder) {
    @Volatile var isCancelled = false
    @Volatile var onProgress: ((BuildProgress) -> Unit)? = null
    val thread = Thread(::run, THREAD).apply { isDaemon = true }

    private fun run() {
      // Not even an Error gets out, as Java would print it right into what the session draws.
      val isMade = runCatching { warm(order) { onProgress?.invoke(it) } }.isSuccess
      if (isMade) made = order else if (!isCancelled) failed += order.digest
    }
  }

  /**
   * The last that was made. Whoever asks for the same with another order has looked since, and
   * found that it is gone.
   */
  @Volatile private var made: SnapshotOrder? = null

  /** What could not be made, and would not the next time either. */
  private val failed = ConcurrentHashMap.newKeySet<String>()
  @Volatile private var job: Job? = null

  /** Until when the room of the last that was cancelled may still come back. */
  private var roomIsDueUntil: Long? = null

  /**
   * Starts with [order], unless something is under way or this has been tried. Costs nothing then,
   * so it can be called at any time, but from one thread only.
   */
  fun begin(order: SnapshotOrder) {
    if (job?.thread?.isAlive == true || order === made || order.digest in failed) return
    job = Job(order).also { it.thread.start() }
  }

  /**
   * Waits for what is under way if that is the [layerZero] that somebody needs now, who then finds
   * it there. [onProgress] hears of its steps meanwhile. Anything else is [cancelled][cancel].
   */
  fun makeWayFor(layerZero: SnapshotOrder?, onProgress: (BuildProgress) -> Unit) {
    val current = job?.takeIf { it.thread.isAlive } ?: return
    if (current.order.digest != layerZero?.digest) return cancel()
    current.onProgress = onProgress
    try {
      current.thread.join()
    } finally {
      current.onProgress = null
    }
  }

  /**
   * Breaks off what is under way, and waits a moment for its end. It interrupts a call to Propel,
   * whose connection ends with that, and Propel gives up a build that nobody listens to.
   */
  fun cancel() {
    val current = job?.takeIf { it.thread.isAlive } ?: return
    current.isCancelled = true
    current.thread.interrupt()
    current.thread.join(CANCEL_MS)
    roomIsDueUntil = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(roomMs)
  }

  /**
   * Runs [call], and again for as long as there is no room only because one that was cancelled had
   * it a moment ago. It is for this side to ask: Propel tells those who wait for room of servers
   * that have ended, but not of builds. [call] hears whether it would be asked again.
   */
  fun <T> onceThereIsRoom(call: (isDue: Boolean) -> T): T {
    while (true) {
      val isDue = isRoomDue()
      try {
        return call(isDue)
      } catch (e: PropelApiException) {
        // The call itself may have cancelled one.
        if (!e.isCapacityExhausted || !isDue && !isRoomDue()) throw e
      }
      Thread.sleep(ROOM_PAUSE_MS)
    }
  }

  private fun isRoomDue() = roomIsDueUntil?.let { it - System.nanoTime() > 0 } ?: false

  companion object {
    const val THREAD = "layer-zero-warmer"
    private const val CANCEL_MS = 2_000L
    private const val ROOM_PAUSE_MS = 250L
    private const val SWITCH = "PROPEL_DEV_SMART_COLD"

    /** Whether the user has it, which is so unless they say no. */
    fun isWanted(environment: (String) -> String?) = environment(SWITCH) != "0"
  }
}
