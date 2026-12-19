package dev.propelmc.companion

import dev.propelmc.companion.sync.Nbt
import dev.propelmc.companion.testing.WorldsServerMock
import java.io.File
import java.io.IOException
import org.bukkit.Difficulty
import org.bukkit.Location
import org.bukkit.World
import org.bukkit.WorldCreator
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.mockbukkit.mockbukkit.MockBukkit

class LevelDatTest {

  @TempDir lateinit var root: File
  private lateinit var world: World

  @BeforeEach
  fun setUp() {
    world = checkNotNull(MockBukkit.mock(WorldsServerMock(root)).createWorld(WorldCreator("dev")))
  }

  @AfterEach fun tearDown() = MockBukkit.unmock()

  private fun levelDat(name: String, vararg data: Pair<String, Any>): LevelDat {
    val file = File(root, name)
    file.outputStream().use { Nbt.write(mapOf("Data" to mapOf(*data)), it) }
    return checkNotNull(LevelDat.read(file))
  }

  private fun written(levelDat: LevelDat): Map<*, *> {
    val file = File(root, "written.dat")
    file.outputStream().use(levelDat::writeTo)
    return Nbt.read(file)["Data"] as Map<*, *>
  }

  private val theServers =
      arrayOf(
          "DataVersion" to 5023,
          "LevelName" to "_propel_void",
          "difficulty_settings" to mapOf("locked" to 1.toByte(), "difficulty" to "easy"),
          "spawn" to mapOf("dimension" to "minecraft:dev", "pos" to intArrayOf(0, 0, 0)),
          "paperSpawnDimension" to "minecraft:dev",
      )

  @Test
  fun `the dev world is the overworld of a level of its own`() {
    world.spawnLocation = Location(world, 20.0, 121.0, -8.0)
    world.difficulty = Difficulty.HARD
    world.isHardcore = true

    val data = written(levelDat("server.dat", *theServers).of(world, kept = null))

    assertEquals(5023, data["DataVersion"])
    assertEquals("dev", data["LevelName"])
    assertEquals(world.gameTime, data["Time"])
    assertEquals("minecraft:overworld", data["paperSpawnDimension"])
    val spawn = data["spawn"] as Map<*, *>
    assertEquals("minecraft:overworld", spawn["dimension"])
    assertArrayEquals(intArrayOf(20, 121, -8), spawn["pos"] as IntArray)
    // MockBukkit has no direction for a spawn.
    assertEquals(0f to 0f, spawn["yaw"] to spawn["pitch"])
    assertEquals(
        mapOf("locked" to 1.toByte(), "difficulty" to "hard", "hardcore" to 1.toByte()),
        data["difficulty_settings"],
    )
  }

  @Test
  fun `what the level had of its own before stays, in the form of this server`() {
    val kept =
        levelDat(
            "kept.dat",
            "DataVersion" to 5000,
            "LevelName" to "My map",
            "DataPacks" to mapOf("Enabled" to listOf("file/mine")),
        )

    val data = written(levelDat("server.dat", *theServers).of(world, kept))

    assertEquals("My map", data["LevelName"])
    assertEquals(mapOf("Enabled" to listOf("file/mine")), data["DataPacks"])
    assertEquals(5023, data["DataVersion"])
  }

  @Test
  fun `a world takes its spawn and its difficulty from it`() {
    levelDat(
            "level.dat",
            "spawn" to mapOf("pos" to intArrayOf(1, 70, 2)),
            "difficulty_settings" to mapOf("difficulty" to "peaceful", "hardcore" to 1.toByte()),
        )
        .applyTo(world)

    assertEquals(Location(world, 1.0, 70.0, 2.0), world.spawnLocation)
    assertEquals(Difficulty.PEACEFUL, world.difficulty)
    assertTrue(world.isHardcore)
  }

  @Test
  fun `what is not in it changes nothing`() {
    val spawn = world.spawnLocation
    val difficulty = world.difficulty

    levelDat("level.dat", "spawn" to mapOf("pos" to intArrayOf(1))).applyTo(world)
    levelDat("level.dat", "difficulty_settings" to mapOf("difficulty" to "odd")).applyTo(world)

    assertEquals(spawn to difficulty, world.spawnLocation to world.difficulty)
  }

  @Test
  fun `no file is none, and another file is refused`() {
    assertNull(LevelDat.read(File(root, "missing.dat")))

    val file = File(root, "player.dat")
    file.outputStream().use { Nbt.write(mapOf("Pos" to 1), it) }
    assertThrows(IOException::class.java) { LevelDat.read(file) }
  }
}
