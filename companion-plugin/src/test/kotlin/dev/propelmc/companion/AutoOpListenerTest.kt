package dev.propelmc.companion

import java.io.File
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.mockbukkit.mockbukkit.MockBukkit
import org.mockbukkit.mockbukkit.ServerMock

class AutoOpListenerTest {

  @TempDir lateinit var serverDir: File
  private lateinit var server: ServerMock

  @BeforeEach
  fun setUp() {
    server = MockBukkit.mock()
    val plugin = MockBukkit.createMockPlugin("PropelDev")
    server.pluginManager.registerEvents(AutoOpListener(serverDir), plugin)
  }

  @AfterEach
  fun tearDown() {
    MockBukkit.unmock()
  }

  private fun banlist(content: String) {
    File(serverDir, ".propel-dev").mkdirs()
    File(serverDir, ".propel-dev/op-banlist.json").writeText(content)
  }

  @Test
  fun `a joining player is opped`() {
    assertTrue(server.addPlayer("Alice").isOp)
  }

  @Test
  fun `a deopped player stays deopped and others are still opped`() {
    banlist("""["Bob"]""")
    assertFalse(server.addPlayer("Bob").isOp)
    assertTrue(server.addPlayer("Alice").isOp)
  }

  @Test
  fun `the banlist is read on every join`() {
    assertTrue(server.addPlayer("Alice").isOp)
    banlist("""["Carol"]""")
    assertFalse(server.addPlayer("Carol").isOp)
  }

  @ParameterizedTest
  @ValueSource(strings = ["", "{not json", """{"Bob":true}""", "null", "[null]"])
  fun `a damaged banlist does not stop the op`(content: String) {
    banlist(content)
    assertTrue(server.addPlayer("Bob").isOp)
    assertEquals(1, server.onlinePlayers.size)
  }

  @Test
  fun `an unreadable banlist does not stop the op`() {
    File(serverDir, ".propel-dev/op-banlist.json").mkdirs() // a directory: reading it throws
    assertTrue(server.addPlayer("Bob").isOp)
  }
}
