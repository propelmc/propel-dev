package dev.propelmc.companion

import java.net.ServerSocket
import java.net.Socket
import org.bukkit.event.server.ServerLoadEvent
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockbukkit.mockbukkit.MockBukkit
import org.mockbukkit.mockbukkit.ServerMock

/** The companion as Paper runs it: its own `plugin.yml`, command, listeners and socket. */
class PropelDevCompanionPluginTest {

  private lateinit var server: ServerMock
  private lateinit var plugin: PropelDevCompanionPlugin

  @BeforeEach
  fun setUp() {
    val free = runCatching { ServerSocket(CompanionSocketServer.DEFAULT_PORT).close() }.isSuccess
    assumeTrue(free, "port ${CompanionSocketServer.DEFAULT_PORT} is in use on this host")
    server = MockBukkit.mock()
    plugin = MockBukkit.load(PropelDevCompanionPlugin::class.java)
  }

  @AfterEach
  fun tearDown() {
    if (MockBukkit.isMocked()) MockBukkit.unmock()
  }

  private fun handshake(token: String): String? =
      Socket("127.0.0.1", CompanionSocketServer.DEFAULT_PORT).use { socket ->
        socket.soTimeout = 5_000
        val version = CompanionSocketServer.PROTOCOL_VERSION
        socket.outputStream.write(
            """{"type":"hello","token":"$token","protocolVersion":$version}${"\n"}""".toByteArray()
        )
        socket.inputStream.bufferedReader().readLine()
      }

  @Test
  fun `plugin yml names the companion`() {
    assertEquals("PropelDev", plugin.name)
    assertTrue(plugin.isEnabled)
  }

  @Test
  fun `nobody gets in before the session token is known`() {
    assertNull(handshake(""))
    plugin.sessionToken = "secret"
    assertTrue(handshake("secret")!!.contains("\"welcome\""))
  }

  @Test
  fun `readiness follows ServerLoadEvent`() {
    plugin.sessionToken = "secret"
    assertTrue(handshake("secret")!!.contains("\"serverReady\":false"))
    server.pluginManager.callEvent(ServerLoadEvent(ServerLoadEvent.LoadType.STARTUP))
    assertTrue(handshake("secret")!!.contains("\"serverReady\":true"))
  }

  @Test
  fun `warmup-world runs the warmup and prints the line the recipe waits for`() {
    val console = server.consoleSender
    assertTrue(server.dispatchCommand(console, "propeldev warmup-world"))
    val line = console.nextMessage()!!
    assertTrue(line.startsWith(PropelDevCompanionPlugin.WARMUP_DONE), line)
    assertNull(server.getWorld(WorldRefresher.WARMUP_WORLD_NAME), "the world must be gone again")
  }

  @Test
  fun `an unknown subcommand prints the usage`() {
    val console = server.consoleSender
    server.dispatchCommand(console, "propeldev nonsense")
    assertEquals("/propeldev warmup-world", console.nextMessage())
  }

  @Test
  fun `the subcommand completes`() {
    val command = checkNotNull(plugin.getCommand("propeldev"))
    val console = server.consoleSender
    assertEquals(
        listOf("warmup-world"),
        plugin.onTabComplete(console, command, "propeldev", arrayOf("warm")),
    )
    assertEquals(
        emptyList<String>(),
        plugin.onTabComplete(console, command, "propeldev", arrayOf("warmup-world", "")),
    )
  }

  @Test
  fun `disabling closes the socket`() {
    server.pluginManager.disablePlugin(plugin)
    assertThrows(java.net.ConnectException::class.java) { handshake("x") }
  }
}
