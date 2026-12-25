package dev.propelmc.companion

import dev.propelmc.companion.testing.WorldsServerMock
import java.io.File
import java.io.IOException
import org.bukkit.WorldCreator
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import org.mockbukkit.mockbukkit.MockBukkit

/** On both sides of Paper 1.21.4, the first that can save one world with its chunks. */
class WorldSaverTest {

  @TempDir lateinit var root: File
  private lateinit var server: WorldsServerMock
  private val command = "minecraft:save-all flush"

  @BeforeEach
  fun setUp() {
    server = MockBukkit.mock(WorldsServerMock(root))
    server.addDefaultWorld()
    server.createWorld(WorldCreator("dev"))
  }

  @AfterEach fun tearDown() = MockBukkit.unmock()

  @Test
  fun `one world is saved alone where Paper can do that`() {
    WorldSaver(server).save(listOf(checkNotNull(server.getWorld("dev"))))

    assertEquals(listOf("dev"), server.saved)
    assertEquals(emptyList<String>(), server.commands)
  }

  @Test
  fun `and else with all others, once`() {
    server.savesOneWorld = false

    WorldSaver(server).save(server.worlds)

    assertEquals(listOf(WorldsServerMock.VOID, "dev"), server.saved)
    assertEquals(listOf(command), server.commands)
  }

  @Test
  fun `the whole level takes the command, and more where that does not wait for the chunks`() {
    for (savesOneWorld in listOf(true, false)) {
      server.savesOneWorld = savesOneWorld
      server.saved.clear()
      server.commands.clear()

      WorldSaver(server).saveLevel()

      assertEquals(listOf(WorldsServerMock.VOID, "dev"), server.saved)
      assertEquals(listOf(command), server.commands)
    }
  }

  @Test
  fun `a server without the command has saved nothing, and says so`() {
    server.hasOwnCommands = false
    server.savesOneWorld = false
    assertThrows<IOException> { WorldSaver(server).save(server.worlds) }
  }
}
