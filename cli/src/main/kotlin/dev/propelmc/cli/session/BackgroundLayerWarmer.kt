package dev.propelmc.cli.session

import dev.propelmc.cli.server.SnapshotOrder
import java.util.concurrent.ConcurrentHashMap

/**
 * Has layer 0 made while the developer plays on a server that did without it, so that the next
 * snapshot can be made in layers. [warm] does it, on a thread of its own.
 *
 * Nobody waits for it and nobody hears of it, not even when it fails. Whoever needs Propel for the
 * session itself calls [cancel] first. Only what was cancelled is tried again.
 */
internal class BackgroundLayerWarmer(private val warm: (SnapshotOrder) -> Unit) {
  private inner class Job(val order: SnapshotOrder) {
    @Volatile var isCancelled = false
    val thread =
        Thread(::run, THREAD).apply {
          isDaemon = true
          // Java would print even an error, right into what the session draws.
          setUncaughtExceptionHandler { _, _ -> }
        }

    private fun run() {
      var isDone = false
      try {
        warm(order)
        isDone = true
      } catch (
          @Suppress("TooGenericExceptionCaught", "SwallowedException") // See above.
          _: Exception) {
        // Without it, the next session starts as this one did.
      } finally {
        if (isDone || !isCancelled) settled += order.digest
      }
    }
  }

  /** What there is nothing more to do for: it is there, or it could not be made. */
  private val settled = ConcurrentHashMap.newKeySet<String>()
  @Volatile private var job: Job? = null

  /**
   * Starts with [order], unless something is under way or this has been tried. Costs nothing then,
   * so it can be called at any time, but from one thread only.
   */
  fun begin(order: SnapshotOrder) {
    if (job?.thread?.isAlive == true || order.digest in settled) return
    job = Job(order).also { it.thread.start() }
  }

  /**
   * Breaks off what is under way, and waits a moment for its end. It interrupts a call to Propel,
   * whose connection ends with that, and Propel gives up a build that nobody listens to.
   */
  fun cancel() {
    val current = job ?: return
    current.isCancelled = true
    current.thread.interrupt()
    current.thread.join(CANCEL_MS)
  }

  companion object {
    const val THREAD = "layer-zero-warmer"
    private const val CANCEL_MS = 2_000L
    private const val SWITCH = "PROPEL_DEV_SMART_COLD"

    /** Whether the user has it, which is so unless they say no. */
    fun isWanted(environment: Map<String, String>) = environment[SWITCH] != "0"
  }
}
