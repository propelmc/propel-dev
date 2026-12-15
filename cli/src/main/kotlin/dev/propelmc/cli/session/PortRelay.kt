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
 * Makes the server reachable on a port of the developer's choice (`--port`). Propel picks the port
 * it forwards and has no way to ask for one, so this listens on the loopback and passes every
 * connection on to [target].
 *
 * It outlives the servers of a session: a server in another place only changes the target. A player
 * who is handed over in a reset stays on this port, because Propel sends players back to the
 * address they came in by.
 *
 * Throws an [IOException] when the port is taken.
 */
internal class PortRelay(port: Int) : AutoCloseable {
  /** Where connections go. Null refuses them, as a port that nobody listens on would. */
  @Volatile var target: HostAddress? = null

  private val server =
      ServerSocket().apply {
        if (port != ANY && isTaken(port)) {
          close()
          throw BindException("Address already in use")
        }
        reuseAddress = true
        try {
          bind(InetSocketAddress(InetAddress.getByName(LOOPBACK), port))
        } catch (e: IOException) {
          close()
          throw e
        }
      }

  /** Where players join. */
  val address = HostAddress(LOOPBACK, server.localPort)

  private val open: MutableSet<Socket> = ConcurrentHashMap.newKeySet()

  init {
    daemon("accept", ::accept)
  }

  private fun accept() {
    while (!server.isClosed) {
      try {
        val player = server.accept()
        daemon("connect") { connect(player) }
      } catch (_: IOException) {
        // Closed, or out of something that will be there again, such as file descriptors.
        if (!server.isClosed) Thread.sleep(ACCEPT_PAUSE_MS)
      }
    }
  }

  private fun connect(player: Socket) {
    val upstream = Socket()
    open += listOf(player, upstream)
    try {
      val to = target ?: throw IOException("there is no server")
      upstream.connect(InetSocketAddress(to.host, to.port), CONNECT_TIMEOUT_MS)
      listOf(player, upstream).forEach { it.tcpNoDelay = true }
    } catch (_: IOException) {
      hangUp(player, upstream)
      return
    }
    daemon("down") { pump(upstream, player) }
    pump(player, upstream)
  }

  /** Passes bytes on until either side ends, and then ends both: Minecraft never half-closes. */
  private fun pump(from: Socket, to: Socket) {
    try {
      from.getInputStream().transferTo(to.getOutputStream())
    } catch (_: IOException) {
      // The other direction ended first, or one side broke off.
    } finally {
      hangUp(from, to)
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

  override fun close() {
    server.close()
    hangUp(*open.toTypedArray())
  }

  private fun daemon(name: String, work: () -> Unit) =
      Thread(work, "port-relay-$name").apply {
        isDaemon = true
        start()
      }

  private companion object {
    const val ANY = 0
    const val LOOPBACK = "127.0.0.1"
    const val ACCEPT_PAUSE_MS = 100L
    const val PROBE_TIMEOUT_MS = 500

    /**
     * Whether somebody answers on [port]. One that listens on every address leaves the loopback
     * free to bind on macOS, and would lose its local clients to the relay without a word.
     */
    fun isTaken(port: Int): Boolean =
        try {
          Socket().use { it.connect(InetSocketAddress(LOOPBACK, port), PROBE_TIMEOUT_MS) }
          true
        } catch (_: IOException) {
          false
        }

    const val CONNECT_TIMEOUT_MS = 5_000
  }
}
