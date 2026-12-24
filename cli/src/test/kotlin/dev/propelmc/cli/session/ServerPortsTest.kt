package dev.propelmc.cli.session

import dev.propelmc.cli.config.PropelTomlRules
import dev.propelmc.cli.config.RecipeSynthesizer
import dev.propelmc.cli.propel.HostAddress
import dev.propelmc.cli.propel.Instance
import dev.propelmc.cli.propel.InstancePort
import dev.propelmc.cli.testing.freePort
import dev.propelmc.cli.testing.loopbackServer
import java.io.IOException
import java.net.ServerSocket
import java.net.Socket
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class ServerPortsTest {

  private val number = freePort()
  private val opened = mutableListOf<AutoCloseable>()
  private var ports = ports()

  @AfterEach fun tearDown() = opened.reversed().forEach { it.close() }

  private fun ports(game: PortRelay? = null) = ServerPorts(game).also { opened += it }

  /** A web server on a port of Propel's choice, or on [port]. */
  private fun web(port: Int = 0) = loopbackServer(port).also { opened += it }

  private fun address(port: Int) = HostAddress("127.0.0.1", port)

  /** A server whose ports are forwarded in this way, besides what every one has. */
  private fun server(vararg extra: Pair<Int, Int>): Instance {
    val forwarded = listOf(GAME to GAME_HERE, COMPANION to COMPANION_HERE) + extra
    return Instance(
        ports = forwarded.map { (guest, host) -> InstancePort(guest, null, "127.0.0.1:$host") }
    )
  }

  /** Leads to such a [server]. */
  private fun lead(vararg extra: Pair<Int, Int>, withCompanion: Boolean = true): List<ExtraPort> {
    val instance = server(*extra)
    ports.check(instance)
    ports.leadTo(instance, address(GAME_HERE), withCompanion)
    return ports.extra
  }

  private fun assertLeadsTo(web: ServerSocket, port: Int = number) {
    Socket("127.0.0.1", port).use { browser ->
      browser.getOutputStream().write(PING)
      web.soTimeout = PATIENCE_MS
      web.accept().use { assertEquals(PING, it.getInputStream().read()) }
    }
  }

  private fun assertRefused(port: Int = number) {
    assertThrows(IOException::class.java) { Socket("127.0.0.1", port).close() }
  }

  @Test
  fun `each port is at its own number, whichever server is behind it`() {
    val (first, second) = web() to web()
    assertEquals(
        listOf(ExtraPort(number, address(number))),
        lead(number to first.localPort),
        "and neither the game port nor the companion's is one of them",
    )
    assertLeadsTo(first)
    lead(number to second.localPort)
    assertLeadsTo(second)
  }

  @Test
  fun `between two servers nobody gets in, but the number stays`() {
    lead(number to web().localPort)
    ports.leadNowhere()
    Socket("127.0.0.1", number).use {
      it.soTimeout = PATIENCE_MS
      assertEquals(-1, it.getInputStream().read())
    }
  }

  @Test
  fun `a number that is taken is asked for again with each server`() {
    val web = web()
    val other = web(number)
    val address = address(web.localPort)
    val problem = "Port $number is taken on this machine, so the server's is at $address"
    assertEquals(listOf(ExtraPort(number, address, problem)), lead(number to web.localPort))
    other.close()
    assertEquals(listOf(ExtraPort(number, address(number))), lead(number to web.localPort))
    assertLeadsTo(web)
  }

  @Test
  fun `a number that no server has any more is free again`() {
    val another = freePort()
    val web = web()
    lead(number to web.localPort)
    assertEquals(listOf(another), lead(another to web.localPort).map { it.number })
    assertRefused()
    assertLeadsTo(web, another)
    ports.close()
    assertRefused(another)
  }

  @Test
  fun `where Propel has the same number itself, nothing stands in between`() {
    val before = web()
    lead(number to before.localPort)
    assertEquals(listOf(ExtraPort(number, address(number))), lead(number to number))
    assertRefused()
  }

  @Test
  fun `a number that Propel has for another port is its own`() {
    val another = web()
    lead(number to web().localPort)
    val extra = lead(number to another.localPort, OTHER to number)
    val problem =
        "Port $number is one that Propel uses itself, so the server's is at " +
            address(another.localPort)
    assertEquals(ExtraPort(number, address(another.localPort), problem), extra.first())
    assertRefused()
  }

  @Test
  fun `a number that the next server is reached at is free before anybody connects to it`() {
    lead(number to web().localPort)
    ports.check(server(OTHER to number))
    assertRefused()
  }

  @Test
  fun `without a companion, its port is one like any other`() {
    val extra = lead(withCompanion = false).single()
    assertEquals(COMPANION, extra.number)
  }

  @Test
  fun `the number that players join at stays theirs`() {
    val game = PortRelay(number)
    ports = ports(game)
    val web = web()
    val address = address(web.localPort)
    val problem = "Port $number is where players join (--port), so the server's is at $address"
    assertEquals(listOf(ExtraPort(number, address, problem)), lead(number to web.localPort))
    assertEquals(address(GAME_HERE), game.target)
  }

  private companion object {
    const val GAME = PropelTomlRules.GAME_PORT.toInt()
    const val COMPANION = RecipeSynthesizer.COMPANION_PORT.toInt()
    const val OTHER = 8_123
    const val PING = 42
    const val PATIENCE_MS = 5_000

    /** Nobody listens there. */
    const val GAME_HERE = 1
    const val COMPANION_HERE = 2
  }
}
