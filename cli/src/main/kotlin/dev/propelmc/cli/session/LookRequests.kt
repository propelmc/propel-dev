package dev.propelmc.cli.session

import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException

/**
 * Where another program has the session look for changes now. The watcher takes a moment to notice
 * a save, and `propel dev exec` right after one would go to a server without it.
 *
 * Whoever connects hears [DONE] once [look] has returned. By then the [SessionRecord] says that the
 * session is working, if there was anything to notice. That is all there is to it, so it needs no
 * token. A port, as the path of a socket's file can be too long for the system.
 */
internal class LookRequests(private val look: () -> Unit) : AutoCloseable {
  private val server = ServerSocket(0, BACKLOG, InetAddress.getLoopbackAddress())
  private var thread: Thread? = null

  val port: Int = server.localPort

  /** Whoever has connected before this waits until now. */
  fun start() {
    thread =
        Thread(::serve, "look-requests").apply {
          isDaemon = true
          start()
        }
  }

  /** One after the other: a look is short, and no answer waits for whoever asked. */
  private fun serve() {
    while (!server.isClosed) {
      try {
        server.accept().use {
          look()
          it.getOutputStream().write(DONE)
        }
      } catch (_: IOException) {
        // Closed, or the other side is gone, or there are no file descriptors left just now.
        if (!server.isClosed) Thread.sleep(PAUSE_MS)
      }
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
    private const val BACKLOG = 50
    private const val DONE = '.'.code
    private const val PAUSE_MS = 50L
    private const val CLOSE_MS = 2_000L

    /** Enough for a look at a large project on a busy machine. */
    const val ANSWER_MS = 10_000L

    /** Has the session that listens on [port] look, and returns when it has. */
    fun ask(port: Int, patienceMs: Long): Answer =
        try {
          Socket().use {
            it.soTimeout = patienceMs.toInt()
            it.connect(InetSocketAddress(InetAddress.getLoopbackAddress(), port), it.soTimeout)
            if (it.getInputStream().read() == DONE) Answer.LOOKED else Answer.NOBODY
          }
        } catch (_: SocketTimeoutException) {
          Answer.SILENCE
        } catch (_: IOException) {
          Answer.NOBODY
        }
  }
}
