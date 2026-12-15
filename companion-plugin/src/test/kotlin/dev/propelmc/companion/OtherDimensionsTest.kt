package dev.propelmc.companion

import dev.propelmc.companion.sync.SyncPaths
import dev.propelmc.companion.testing.WorldsServerMock
import java.io.File
import java.io.IOException
import org.bukkit.World
import org.bukkit.WorldCreator
import org.bukkit.event.world.ChunkLoadEvent
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.mockbukkit.mockbukkit.MockBukkit

class OtherDimensionsTest {

  @TempDir lateinit var root: File
  private lateinit var server: WorldsServerMock
  private lateinit var others: OtherDimensions

  @BeforeEach
  fun setUp() {
    server = MockBukkit.mock(WorldsServerMock(root))
    server.addDefaultWorld()
    others = OtherDimensions(server)
  }

  @AfterEach fun tearDown() = MockBukkit.unmock()

  private fun load(world: World?) =
      others.onChunkLoad(ChunkLoadEvent(world!!.getChunkAt(0, 0), false))

  private fun write(path: String, text: String) =
      File(root, path).apply {
        parentFile.mkdirs()
        writeText(text)
      }

  @Test
  fun `finds the two worlds by the name of the default one`() {
    assertNull(others.find(SyncPaths.NETHER))
    server.addOtherDimensions()
    assertEquals(World.Environment.NETHER, others.find(SyncPaths.NETHER)!!.environment)
    assertEquals(World.Environment.THE_END, others.find(SyncPaths.THE_END)!!.environment)
  }

  @Test
  fun `only a chunk of one of the two makes it visited`() {
    server.addOtherDimensions()
    load(server.worlds.first())
    // A world of a plugin's own, which is a nether as well.
    load(server.createWorld(WorldCreator("hell").environment(World.Environment.NETHER)))
    assertTrue(others.visited().isEmpty())

    load(others.find(SyncPaths.THE_END))
    assertEquals(mapOf(SyncPaths.THE_END to others.find(SyncPaths.THE_END)), others.visited())
  }

  @Test
  fun `a world that does not unload keeps its files`() {
    server.addOtherDimensions()
    val stubborn = OtherDimensions(server, unloadWorld = { false })
    var swapped = false

    val failure =
        assertThrows(IOException::class.java) {
          stubborn.replace(SyncPaths.NETHER) { swapped = true }
        }

    assertTrue("could not unload" in failure.message!!)
    assertFalse(swapped)
  }

  @Test
  fun `a world that does not load again is an error`() {
    server.addOtherDimensions()
    server.refusesWorlds = true

    val failure = assertThrows(IOException::class.java) { others.replace(SyncPaths.NETHER) {} }

    assertTrue("refused to load" in failure.message!!)
    assertTrue(others.visited().isEmpty())
  }

  @Test
  fun `the chunks of the old layout move up, and nothing else stays`() {
    for (path in listOf("region/r.0.0.mca", "entities/r.0.0.mca", "data/raids.dat")) {
      write("nether/DIM-1/$path", path)
    }
    write("nether/level.dat", "level")
    write("nether/paper-world.yml", "a: 1")

    OtherDimensions.modernize(File(root, "nether"))

    assertEquals(setOf("region", "entities"), File(root, "nether").list()!!.toSet())
    assertEquals("region/r.0.0.mca", File(root, "nether/region/r.0.0.mca").readText())
  }

  @Test
  fun `the new layout stays as it is`() {
    write("end/region/r.0.0.mca", "an island")
    write("end/data/raids.dat", "raids")

    OtherDimensions.modernize(File(root, "end"))

    assertEquals(setOf("region", "data"), File(root, "end").list()!!.toSet())
  }
}
