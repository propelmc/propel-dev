package dev.propelmc.cli.ipc

import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * One pull between the thread that asked for it and the reader thread that receives it. Either the
 * asking thread gives up before the delta begins, and then nothing is received, or it waits until
 * the delta is all there or the connection is gone: a delta is never applied behind its back.
 */
internal class PendingPull<T>(
    val requestId: String,
    private val receiver: (FilesDelta, InputStream) -> T,
) {
  private enum class Phase {
    WAITING,
    RECEIVING,
    ABANDONED,
  }

  private val phase = AtomicReference(Phase.WAITING)
  private val result = AtomicReference<TransferResult<T>>()
  private val done = CountDownLatch(1)

  // ── The asking thread ───────────────────────────────────────────────

  /**
   * An interrupt gives up as well, and no sooner than anything else may: a delta that has begun is
   * received to its end before the [InterruptedException] is thrown.
   */
  fun await(timeoutMs: Long, isAlive: () -> Boolean): TransferResult<T> =
      try {
        awaitOutcome(timeoutMs, isAlive)
      } catch (e: InterruptedException) {
        if (!phase.compareAndSet(Phase.WAITING, Phase.ABANDONED)) awaitDone()
        throw e
      }

  private fun awaitDone() {
    while (true) {
      try {
        return done.await()
      } catch (_: InterruptedException) {
        // It is on its way out already.
      }
    }
  }

  private fun awaitOutcome(timeoutMs: Long, isAlive: () -> Boolean): TransferResult<T> {
    val deadline = System.currentTimeMillis() + timeoutMs
    while (!done.await(POLL_MS, TimeUnit.MILLISECONDS)) {
      val outcome =
          when {
            !isAlive() -> TransferResult.ServerExited
            System.currentTimeMillis() >= deadline -> TransferResult.TimedOut
            else -> continue
          }
      if (phase.compareAndSet(Phase.WAITING, Phase.ABANDONED)) return outcome
    }
    return result.get()
  }

  // ── The reader thread ───────────────────────────────────────────────

  fun refused(message: String) {
    result.set(TransferResult.Failed(message))
    done.countDown()
  }

  /** A failure to apply the delta is this pull's, and no reason to drop the connection. */
  fun receive(header: FilesDelta, chunks: ChunkInputStream) {
    if (!phase.compareAndSet(Phase.WAITING, Phase.RECEIVING)) return
    result.set(
        try {
          TransferResult.Ok(receiver(header, chunks))
        } catch (
            @Suppress("TooGenericExceptionCaught") // Non-IOException (e.g. InvalidPathException on
            // Windows or UncheckedIOException from Files.list) must fail only this pull, never kill
            // the socket reader thread.
            e: Exception) {
          TransferResult.Failed(e.message ?: e.javaClass.simpleName)
        }
    )
  }

  fun finish() = done.countDown()

  /** Only a delta that was applied before the connection went still counts. */
  fun connectionDropped() {
    if (result.get() !is TransferResult.Ok) result.set(TransferResult.ServerExited)
    done.countDown()
  }

  private companion object {
    const val POLL_MS = 50L
  }
}
