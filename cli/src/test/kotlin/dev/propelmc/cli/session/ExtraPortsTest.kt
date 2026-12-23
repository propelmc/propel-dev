package dev.propelmc.cli.session

import dev.propelmc.cli.testing.SessionTestBase
import dev.propelmc.cli.testing.freePort
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** The `network.ports` of a project, such as that of a plugin's web map, over a whole session. */
internal class ExtraPortsTest : SessionTestBase() {

  private val number = freePort()

  private fun recipeWith(port: Int) = write("propel.toml", "$RECIPE\n[network]\nports = [$port]\n")

  private fun serversOwn(port: Int = number) = host.live!!.extraPorts.getValue(port)

  private fun assertReachable(port: Int = number) {
    Socket("127.0.0.1", port).use { browser ->
      serversOwn(port).accept().use { server ->
        server.getOutputStream().write(PAGE)
        assertEquals(PAGE, browser.getInputStream().read())
      }
    }
  }

  @Test
  fun `a port is at its own number with every server, and is shown once`() {
    recipeWith(number)
    beginAndWatch(port = freePort()) // Or the address to join at would be news.
    assertReachable()
    assertSaid("Port $number:")
    assertSaid("127.0.0.1:$number")
    val before = timesSaid("Port $number:")
    assertTrue("reset" in eventsOf { save(1, "added") })
    assertReachable()
    assertEquals(before, timesSaid("Port $number:"), "the second time it is no news")
    assertNotSaid("Port $COMPANION:")
    assertNotSaid("Port $GAME:")
  }

  @Test
  fun `the session does without a number that is taken, until a server finds it free`() {
    recipeWith(number)
    ServerSocket(number, 1, InetAddress.getLoopbackAddress()).use {
      beginAndWatch()
      val own = "127.0.0.1:${serversOwn().localPort}"
      assertSaid("Port $number is taken on this machine, so the server's is at $own")
    }
    round(WATCHING) { save(1, "added") }
    assertReachable()
    assertSaid("127.0.0.1:$number")
  }

  @Test
  fun `a port that propel_toml has only now replaces the one that it had`() {
    recipeWith(number)
    beginAndWatch()
    val another = freePort()
    round(WATCHING) { recipeWith(another) }
    assertReachable(another)
    assertSaid("Port $another:")
    assertThrows(IOException::class.java) { Socket("127.0.0.1", number).close() }
  }

  @Test
  fun `--port comes first where both are the same`() {
    recipeWith(number)
    beginAndWatch(port = number)
    Socket("127.0.0.1", number).use { player ->
      host.live!!.gamePort.accept().use { server ->
        server.getOutputStream().write(PAGE)
        assertEquals(PAGE, player.getInputStream().read())
      }
    }
    assertSaid("Port $number is where players join (--port)")
  }

  @Test
  fun `the end of the session frees the number`() {
    recipeWith(number)
    beginAndWatch().stop()
    ServerSocket(number, 1, InetAddress.getLoopbackAddress()).close()
  }

  private companion object {
    const val PAGE = 7
    const val GAME = 25_565
    const val COMPANION = 7_173
  }
}
