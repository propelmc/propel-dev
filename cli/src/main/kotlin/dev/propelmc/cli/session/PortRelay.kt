package dev.propelmc.cli.session

import dev.propelmc.cli.propel.HostAddress
import java.io.IOException
import java.net.BindException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap

/**
 * Makes a port of the server reachable on one of the developer's choice. Propel picks the port it
 * forwards and has no way to ask for one, so this listens on the loopback and passes every
 * connection on to [target].
 *
 * It outlives the servers of a session: a server in another place only changes the target. A player
 * who is handed over in a reset stays on this port, because Propel sends players back to the
 * address they came in by.
 *
 * Throws a [PortTakenException] when somebody else has the port, and another [IOException] when it
 * cannot be had at all.
 */
internal class PortRelay(port: Int) : AutoCloseable {
  /** Where connections go. Null refuses them, as a port that nobody listens on would. */
  @Volatile var target: HostAddress? = null

  private val server =
      ServerSocket().apply {
        if (port != ANY && isTaken(port)) {
          close()
          throw PortTakenException()
        }
        reuseAddress = true
        try {
          bind(InetSocketAddress(InetAddress.getByName(LOOPBACK), port))
        } catch (e: IOException) {
          close()
          // As every system words it. The other reasons, such as missing rights, are told as they
          // are.
          throw if ("already in use" in e.message.orEmpty()) PortTakenException() else e
        }
      }

  /** Where to connect to. */
  val address = HostAddress(LOOPBACK, server.localPort)

  private val open: MutableSet<Socket> = ConcurrentHashMap.newKeySet()

  private val acceptor = daemon("accept", ::accept)

  private fun accept() {
    while (!server.isClosed) {
      try {
        val client = server.accept()
        open += client
        daemon("connect") { connect(client) }
      } catch (_: IOException) {
        // Closed, or out of something that will be there again, such as file descriptors.
        if (!server.isClosed) Thread.sleep(ACCEPT_PAUSE_MS)
      }
    }
  }

  private fun connect(client: Socket) {
    val upstream = Socket()
    open += upstream
    try {
      if (server.isClosed) throw IOException("too late for close() to end this one")
      val to = target ?: throw IOException("there is no server")
      upstream.connect(InetSocketAddress(to.host, to.port), CONNECT_TIMEOUT_MS)
      listOf(client, upstream).forEach { it.tcpNoDelay = true }
      val down = daemon("down") { pump(upstream, client) }
      pump(client, upstream)
      down.join()
    } catch (_: IOException) {
      // Nobody is there, which the client learns from the end of its connection.
    } finally {
      hangUp(client, upstream)
    }
  }

  /**
   * Passes bytes on until [from] has said all that it has to say, and tells [to] so. That one may
   * still be answering: a client can end its request in this way and then wait for the response.
   */
  private fun pump(from: Socket, to: Socket) {
    try {
      from.getInputStream().transferTo(to.getOutputStream())
      to.shutdownOutput()
    } catch (_: IOException) {
      hangUp(from, to) // One side broke off, so nobody is left to hear the other.
    }
  }

  private fun hangUp(vararg sockets: Socket) {
    for (socket in sockets) {
      open -= socket
      try {
        socket.close()
      } catch (_: IOException) {
        // It is closed either way.
      }
    }
  }

  /** The port is free once this returns. */
  override fun close() {
    server.close()
    // Linux keeps the port open, and answers there, until nobody waits for a connection any more.
    acceptor.join(CLOSE_TIMEOUT_MS)
    hangUp(*open.toTypedArray())
  }

  private fun daemon(name: String, work: () -> Unit) =
      Thread(work, "port-relay-$name").apply {
        isDaemon = true
        start()
      }

  companion object {
    private const val ANY = 0
    private const val LOOPBACK = "127.0.0.1"
    private const val ACCEPT_PAUSE_MS = 100L
    private const val PROBE_TIMEOUT_MS = 500
    private const val CONNECT_TIMEOUT_MS = 5_000
    private const val CLOSE_TIMEOUT_MS = 1_000L

    /** Of both kinds: `localhost` is either, and a browser tries the second one first. */
    private val LOOPBACKS = listOf(LOOPBACK, "::1")

    /**
     * Whether somebody answers on [port]. One that listens on every address leaves the loopback
     * free to bind on macOS, and would lose its local clients to the relay without a word. One that
     * listens on the other kind of loopback would keep those that come by name.
     */
    private fun isTaken(port: Int): Boolean = LOOPBACKS.any { host ->
      try {
        Socket().use { it.connect(InetSocketAddress(host, port), PROBE_TIMEOUT_MS) }
        true
      } catch (_: IOException) {
        false
      }
    }
  }
}

/** Somebody else listens on the port. */
internal class PortTakenException : BindException("Address already in use")
