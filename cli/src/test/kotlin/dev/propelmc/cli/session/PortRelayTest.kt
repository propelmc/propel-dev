package dev.propelmc.cli.session

import dev.propelmc.cli.propel.HostAddress
import dev.propelmc.cli.testing.freePort
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test

class PortRelayTest {

  private val relay = PortRelay(0) // Any free port.

  @AfterEach fun tearDown() = relay.close()

  private fun server() = ServerSocket(0, 5, InetAddress.getLoopbackAddress())

  private fun join() = Socket(relay.address.host, relay.address.port).apply { soTimeout = 5_000 }

  /** -1 however the connection ended: an abrupt end may come as a reset. */
  private fun Socket.readByte(): Int =
      try {
        getInputStream().read()
      } catch (_: SocketException) {
        -1
      }

  private fun ServerSocket.address() = HostAddress("127.0.0.1", localPort)

  @Test
  fun `passes bytes on in both directions, to the server of the moment`() {
    for (answer in 1..2) {
      server().use { server ->
        relay.target = server.address()
        join().use { player ->
          player.getOutputStream().write(42)
          server.accept().use { connection ->
            assertEquals(42, connection.getInputStream().read())
            connection.getOutputStream().write(answer)
            assertEquals(answer, player.readByte())
          }
        }
      }
    }
  }

  @Test
  fun `a connection stays with its server when the next one comes`() {
    server().use { first ->
      relay.target = first.address()
      join().use { player ->
        first.accept().use { connection ->
          relay.target = null
          connection.getOutputStream().write(7)
          assertEquals(7, player.readByte())
        }
      }
    }
  }

  @Test
  fun `when the server hangs up, the player is, and the other way round`() {
    server().use { server ->
      relay.target = server.address()
      join().use { player ->
        server.accept().close()
        assertEquals(-1, player.readByte())
      }
      val player = join()
      server.accept().use { connection ->
        connection.soTimeout = 5_000
        player.close()
        assertEquals(-1, connection.readByte())
      }
    }
  }

  @Test
  fun `whoever has nothing more to say still gets the answer, and the other way round`() {
    server().use { server ->
      relay.target = server.address()
      join().use { client ->
        server.accept().use { connection ->
          connection.soTimeout = 5_000
          client.getOutputStream().write(1)
          client.shutdownOutput()
          assertEquals(listOf(1, -1), List(2) { connection.readByte() })
          connection.getOutputStream().write(2)
          connection.shutdownOutput()
          assertEquals(listOf(2, -1), List(2) { client.readByte() })
        }
      }
      join().use { client ->
        server.accept().use { connection ->
          connection.soTimeout = 5_000
          connection.shutdownOutput()
          assertEquals(-1, client.readByte())
          client.getOutputStream().write(3)
          assertEquals(3, connection.readByte())
        }
      }
    }
  }

  @Test
  fun `a server that breaks off ends its client, which may still be talking`() {
    server().use { server ->
      relay.target = server.address()
      join().use { client ->
        server.accept().run {
          setSoLinger(true, 0) // Ends with a reset, as a process that was killed may.
          close()
        }
        assertEquals(-1, client.readByte())
        assertThrows(IOException::class.java) {
          repeat(100) {
            client.getOutputStream().write(1)
            Thread.sleep(10)
          }
        }
      }
    }
  }

  @Test
  fun `without a server, or with one that is gone, nobody gets in`() {
    join().use { assertEquals(-1, it.readByte()) }

    relay.target = server().use { it.address() }
    join().use { assertEquals(-1, it.readByte()) }
  }

  @Test
  fun `closing ends every connection and frees the port`() {
    server().use { server ->
      relay.target = server.address()
      join().use { player ->
        server.accept().use {
          relay.close()
          assertEquals(-1, player.readByte())
        }
      }
    }
    PortRelay(relay.address.port).close()
  }

  @Test
  fun `the port is free as soon as the relay is closed`() {
    // Linux had it answer for a moment longer, now and then.
    repeat(300) {
      val port = PortRelay(0).use { it.address.port }
      assertThrows(IOException::class.java) { Socket("127.0.0.1", port).close() }
    }
  }

  @Test
  fun `a port that is taken is refused`() {
    assertThrows(PortTakenException::class.java) { PortRelay(relay.address.port) }
  }

  @Test
  fun `a port that somebody has on every address is taken too`() {
    // macOS would let the relay have it on the loopback, in front of the one that was there.
    ServerSocket(0).use { wildcard ->
      assertThrows(PortTakenException::class.java) { PortRelay(wildcard.localPort) }
    }
  }

  @Test
  fun `so is one that somebody has on the IPv6 loopback, where localhost may lead`() {
    val server =
        try {
          ServerSocket(freePort(), 1, InetAddress.getByName("::1"))
        } catch (e: IOException) {
          assumeTrue(false, "no IPv6 here: $e")
          return
        }
    server.use { assertThrows(PortTakenException::class.java) { PortRelay(it.localPort) } }
  }
}
