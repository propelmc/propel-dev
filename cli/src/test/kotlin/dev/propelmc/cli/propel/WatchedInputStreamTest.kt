package dev.propelmc.cli.propel

import java.io.IOException
import java.io.InputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.net.SocketTimeoutException
import java.util.concurrent.CountDownLatch
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class WatchedInputStreamTest {

  private val disconnected = CountDownLatch(1)

  private fun watched(source: InputStream, timeoutMs: Long = 50) =
      WatchedInputStream(source, timeoutMs, disconnected::countDown)

  @Test
  fun `passes on what comes in time`() {
    val input = watched(byteArrayOf(1, -1).inputStream(), timeoutMs = 5_000)

    assertEquals(2, input.available())
    assertEquals(listOf(1, 255, -1), List(3) { input.read() })
    assertEquals(1, disconnected.count)
  }

  /** Reads from a source that waits for the connection to close and then ends as [end] says. */
  private fun readTooLong(end: () -> Int) {
    val source =
        object : InputStream() {
          override fun read(): Int {
            disconnected.await()
            return end()
          }
        }
    val e = assertThrows(SocketTimeoutException::class.java) { watched(source).read() }
    assertEquals("no data for 50 ms", e.message)
  }

  @Test
  fun `a read that takes too long is a timeout when the source then ends`() = readTooLong { -1 }

  @Test
  fun `a read that takes too long is a timeout when the source then fails`() = readTooLong {
    throw IOException("closed")
  }

  @Test
  fun `another failure is passed on as it is`() {
    val broken = IOException("reset")
    val source =
        object : InputStream() {
          override fun read(): Int = throw broken
        }

    assertSame(broken, assertThrows(IOException::class.java) { watched(source, 5_000).read() })
  }

  @Test
  fun `every read has the whole time, and the time can change`() {
    val writer = PipedOutputStream()
    val input = watched(PipedInputStream(writer), timeoutMs = 5_000)
    writer.write(1)
    assertEquals(1, input.read())

    input.timeoutMs = 50
    val start = System.nanoTime()
    val reading = Thread { runCatching { input.read() } }.apply { start() }
    disconnected.await()
    assertTrue(System.nanoTime() - start >= 50_000_000)
    reading.interrupt()
    reading.join()
  }

  @Test
  fun `closing it disconnects`() {
    watched(InputStream.nullInputStream()).close()

    assertEquals(0, disconnected.count)
  }
}
