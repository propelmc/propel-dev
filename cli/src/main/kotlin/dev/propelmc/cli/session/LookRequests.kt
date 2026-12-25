package dev.propelmc.cli.session

import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel

/**
 * Where another program has the session look for changes now. The watcher takes a moment to notice
 * a save, and `propel dev exec` right after one would go to a server without it.
 *
 * Whoever connects hears [DONE] once [look] has returned. By then the [SessionRecord] says that the
 * session is working, if there was anything to notice. If [look] says that the record is not to be
 * trusted, they hear nothing. That is all there is to it, so it needs no token. A port, as the path
 * of a socket's file can be too long for the system.
 */
internal class LookRequests(private val look: () -> Boolean) : AutoCloseable {
  private val server =
      ServerSocketChannel.open().bind(InetSocketAddress(loopback(), 0), MOST_AT_ONCE)
  private var thread: Thread? = null

  val port: Int = server.socket().localPort

  /** Whoever has connected before this waits until now. */
  fun start() {
    thread =
        Thread(::serve, "look-requests").apply {
          isDaemon = true
          start()
        }
  }

  private fun serve() {
    val waiting = mutableListOf<SocketChannel>()
    while (server.isOpen) {
      try {
        accept(waiting)
        if (look()) waiting.forEach(::answer)
      } catch (_: IOException) {
        // Closed, or there are no file descriptors left just now.
        if (server.isOpen) Thread.sleep(PAUSE_MS)
      } finally {
        waiting.forEach(SocketChannel::close)
        waiting.clear()
      }
    }
  }

  /**
   * Takes everybody who is there, once somebody is. One look is for all of them, as they had saved
   * by then. With one for each, many would wait for longer than anybody does.
   */
  private fun accept(waiting: MutableList<SocketChannel>) {
    server.configureBlocking(true)
    waiting += server.accept()
    server.configureBlocking(false)
    while (waiting.size < MOST_AT_ONCE) waiting += server.accept() ?: return
  }

  private fun answer(client: SocketChannel) {
    try {
      client.write(ByteBuffer.wrap(byteArrayOf(DONE)))
    } catch (_: IOException) {
      // Whoever it was is gone.
    }
  }

  override fun close() {
    server.close()
    thread?.join(CLOSE_MS)
  }

  /** What became of a request. */
  enum class Answer {
    LOOKED,

    /** The session has only just begun, or is about to end. */
    NOBODY,

    /** Somebody is there and does nothing, as a session that is suspended. */
    SILENCE,
  }

  companion object {
    private const val MOST_AT_ONCE = 200
    private const val DONE = '.'.code.toByte()
    private const val PAUSE_MS = 50L
    private const val CLOSE_MS = 2_000L

    /** Enough for a look at a large project on a busy machine. */
    const val ANSWER_MS = 10_000L

    private fun loopback() = InetAddress.getLoopbackAddress()

    /** Has the session that listens on [port] look, and returns when it has. */
    fun ask(port: Int, patienceMs: Long): Answer =
        try {
          Socket().use {
            it.soTimeout = patienceMs.toInt()
            it.connect(InetSocketAddress(loopback(), port), it.soTimeout)
            if (it.getInputStream().read() == DONE.toInt()) Answer.LOOKED else Answer.NOBODY
          }
        } catch (_: SocketTimeoutException) {
          Answer.SILENCE
        } catch (_: IOException) {
          Answer.NOBODY
        }
  }
}
