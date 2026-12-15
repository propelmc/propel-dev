package dev.propelmc.companion

import dev.propelmc.companion.testing.WorldsServerMock
import java.io.File
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.mockbukkit.mockbukkit.MockBukkit

/** The two layouts as they were found on Paper 1.21.11 and 26.3. */
class WorldLayoutTest {

  @TempDir lateinit var root: File
  private val key = { name: String -> name.lowercase().replace(' ', '_') }

  @AfterEach
  fun tearDown() {
    if (MockBukkit.isMocked()) MockBukkit.unmock()
  }

  private fun legacy() = WorldLayout(root, File(root, "void"), key)

  /** The server names its default world relative to its own directory. */
  private fun modern() = WorldLayout(root, File(root, "./void/dimensions/minecraft/overworld"), key)

  @Test
  fun `up to 1_21 a world is a directory of the server's`() {
    val layout = legacy()

    assertFalse(layout.isModern)
    assertEquals(listOf(File(root, "My World")), layout.candidates("My World"))
    assertEquals(File(root, "My World"), layout.placeFor("My World", levelDat = true))
    assertNull(layout.placeFor("My World", levelDat = false), "that one is from 26 or later")
    assertEquals(
        mapOf(
            "data" to File(root, "void/playerdata"),
            "stats" to File(root, "void/stats"),
            "advancements" to File(root, "void/advancements"),
        ),
        layout.players,
    )
  }

  @Test
  fun `from 26 on a world is a dimension of the level`() {
    val layout = modern()
    val dimension = File(root, "void/dimensions/minecraft/my_world")

    assertTrue(layout.isModern)
    assertEquals(listOf(File(root, "My World"), dimension), layout.candidates("My World"))
    assertEquals(dimension, layout.placeFor("My World", levelDat = false))
    assertEquals(File(root, "My World"), layout.placeFor("My World", levelDat = true))
    assertEquals(
        mapOf(
            "data" to File(root, "void/players/data"),
            "stats" to File(root, "void/players/stats"),
            "advancements" to File(root, "void/players/advancements"),
        ),
        layout.players,
    )
  }

  @Test
  fun `knows a world it can load`() {
    File(root, "dev").mkdirs()
    assertFalse(legacy().hasWorld("dev"), "a directory alone is no world")
    assertFalse(modern().hasWorld("dev"))
    File(root, "dev/level.dat").writeText("")
    assertTrue(legacy().hasWorld("dev"))
    assertTrue(modern().hasWorld("dev"), "26 imports it")

    val dimension = File(root, "void/dimensions/minecraft/other")
    dimension.mkdirs()
    assertFalse(modern().hasWorld("other"), "an empty directory is what a failed load leaves")
    File(dimension, "region").mkdirs()
    assertTrue(modern().hasWorld("other"))
    assertFalse(legacy().hasWorld("other"))
  }

  @Test
  fun `asks the server which layout it has`() {
    for (modern in listOf(false, true)) {
      val server = MockBukkit.mock(WorldsServerMock(root, modern))
      server.addDefaultWorld()

      val layout = WorldLayout.of(server, root)

      assertEquals(modern, layout.isModern)
      if (modern) {
        val dimension = File(root, "${WorldsServerMock.VOID}/dimensions/minecraft/my_world")
        assertEquals(dimension, layout.placeFor("My World", levelDat = false))
      }
      MockBukkit.unmock()
    }
  }
}
