package dev.propelmc.cli.propel

import java.io.IOException
import java.io.InputStream
import java.net.SocketTimeoutException
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * [source] with a limit on how long one read may wait. Neither transport has a read timeout of its
 * own, so a timer closes the connection under a read that takes too long. Wrap it in a buffer: each
 * read here starts a timer.
 */
internal class WatchedInputStream(
    private val source: InputStream,
    @Volatile var timeoutMs: Long,
    /** Ends the connection, and with it a read that is waiting on another thread. */
    private val disconnect: () -> Unit,
) : InputStream() {
  @Volatile private var timedOut = false

  override fun read(): Int {
    val one = ByteArray(1)
    return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and BYTE
  }

  override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
    val limit = timeoutMs
    val timer =
        TIMERS.schedule(
            {
              timedOut = true
              disconnect()
            },
            limit,
            TimeUnit.MILLISECONDS,
        )
    val count =
        try {
          source.read(buffer, offset, length)
        } catch (e: IOException) {
          throw if (timedOut) timeout(limit, e) else e
        } finally {
          timer.cancel(false)
        }
    // Closed under it, a source may also just say that it has ended.
    if (timedOut) throw timeout(limit, null)
    return count
  }

  override fun available(): Int = source.available()

  override fun close() = disconnect()

  private fun timeout(limit: Long, cause: IOException?): IOException =
      SocketTimeoutException("no data for $limit ms").apply { cause?.let(::initCause) }

  private companion object {
    const val BYTE = 0xff

    val TIMERS =
        ScheduledThreadPoolExecutor(1) { task ->
              Thread(task, "propel-api-timeouts").apply { isDaemon = true }
            }
            .apply { removeOnCancelPolicy = true }
  }
}
