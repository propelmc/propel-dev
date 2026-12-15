package dev.propelmc.cli.propel

import java.io.BufferedReader
import java.io.IOException

/**
 * A server's log, read on a thread of its own until the server ends, the connection drops or
 * [close] is called. Lines arrive in order; none arrives after [close] has returned, unless it was
 * called from within [onLine].
 */
internal class LogStream(
    private val response: TransportResponse,
    private val onLine: (LogLine) -> Unit,
    private val decode: (String) -> LogLine?,
) : AutoCloseable {
  @Volatile private var closed = false

  /** Why the stream broke off, or null while it runs and after a normal end. */
  @Volatile
  var failure: IOException? = null
    private set

  private val reader =
      Thread(::read, "propel-log-stream").apply {
        isDaemon = true
        start()
      }

  val isRunning: Boolean
    get() = reader.isAlive

  private fun read() {
    try {
      response.body.bufferedReader().use(::readLines)
    } catch (e: IOException) {
      if (!closed) failure = e
    }
  }

  private fun readLines(lines: BufferedReader) {
    while (!closed) {
      val line = lines.readLine() ?: return
      // An empty line only shows that the connection is alive.
      if (line.isNotEmpty()) decode(line)?.let { if (!closed) onLine(it) }
    }
  }

  /** Waits for the end of the log, for at most [timeoutMs]; false when it goes on. */
  fun join(timeoutMs: Long): Boolean {
    reader.join(timeoutMs)
    return !reader.isAlive
  }

  override fun close() {
    closed = true
    response.close()
    if (Thread.currentThread() !== reader) reader.join(JOIN_TIMEOUT_MS)
  }

  private companion object {
    const val JOIN_TIMEOUT_MS = 2_000L
  }
}
