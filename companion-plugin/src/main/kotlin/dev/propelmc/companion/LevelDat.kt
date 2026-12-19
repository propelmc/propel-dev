package dev.propelmc.companion

import dev.propelmc.companion.sync.Nbt
import dev.propelmc.companion.sync.SyncPaths
import java.io.File
import java.io.IOException
import java.io.OutputStream
import org.bukkit.Difficulty
import org.bukkit.Location
import org.bukkit.World

/**
 * The `level.dat` of a level, from Minecraft 26 on. There a world that a plugin loads has none of
 * its own, but is a dimension of the server's level. The dev world is one of those here, and the
 * overworld of a level of its own wherever else it is used: in the project's files, in Propel Box
 * or in any other server. So a pull writes the file that makes it one, and a refresh takes from it
 * what such a level says about its overworld.
 */
internal class LevelDat private constructor(private val data: Map<String, Any>) {

  fun writeTo(out: OutputStream) = Nbt.write(mapOf(DATA to data), out)

  /**
   * This server's own file as the one of a level whose overworld is [world]. What [kept] says, the
   * file that the level had before, stays: its name, its data packs and what else a server leaves
   * alone.
   */
  fun of(world: World, kept: LevelDat?): LevelDat {
    val spawn = world.spawnLocation
    val changes =
        mapOf(
            "LevelName" to (kept?.data?.get("LevelName") ?: world.name),
            "Time" to world.gameTime,
            PAPER_DIMENSION to OVERWORLD,
            SPAWN to
                mapOf(
                    DIMENSION to OVERWORLD,
                    POSITION to intArrayOf(spawn.blockX, spawn.blockY, spawn.blockZ),
                    YAW to spawn.yaw,
                    PITCH to spawn.pitch,
                ),
            SETTINGS to
                (data[SETTINGS] as? Map<*, *>).orEmpty() +
                    mapOf(
                        DIFFICULTY to world.difficulty.name.lowercase(),
                        HARDCORE to (if (world.isHardcore) 1 else 0).toByte(),
                    ),
        )
    return LevelDat(data + kept?.data.orEmpty() + data.filterKeys { it in THE_SERVERS } + changes)
  }

  /** Has [world] start as the overworld of this level would. What is not in here stays. */
  fun applyTo(world: World) {
    val spawn = data[SPAWN] as? Map<*, *>
    val position = spawn?.get(POSITION) as? IntArray
    if (position?.size == AXES) {
      val (x, y, z) = position.map(Int::toDouble)
      val yaw = spawn[YAW] as? Float ?: 0f
      val pitch = spawn[PITCH] as? Float ?: 0f
      world.setSpawnLocation(Location(world, x, y, z, yaw, pitch))
    }
    val settings = data[SETTINGS] as? Map<*, *> ?: return
    Difficulty.entries
        .find { it.name.equals(settings[DIFFICULTY] as? String, ignoreCase = true) }
        ?.let { world.difficulty = it }
    (settings[HARDCORE] as? Byte)?.let { world.isHardcore = it != 0.toByte() }
  }

  companion object {
    private const val DATA = "Data"
    private const val OVERWORLD = "minecraft:overworld"
    private const val PAPER_DIMENSION = "paperSpawnDimension"
    private const val SPAWN = "spawn"
    private const val DIMENSION = "dimension"
    private const val POSITION = "pos"
    private const val YAW = "yaw"
    private const val PITCH = "pitch"
    private const val SETTINGS = "difficulty_settings"
    private const val DIFFICULTY = "difficulty"
    private const val HARDCORE = "hardcore"
    private const val AXES = 3

    /** What says in which form the rest is, and so has to be from the server that writes it. */
    private val THE_SERVERS =
        setOf(
            "DataVersion",
            "Version",
            "version",
            "version_history",
            "initialized",
            "Bukkit.Version",
            "ServerBrands",
            "WasModded",
            "LastPlayed",
        )

    /** Where a push leaves the one that came with the dev world. */
    fun keptIn(serverRoot: File): File =
        File(serverRoot, "${PropelDevCompanionPlugin.STATE_DIR}/${SyncPaths.LEVEL_DAT}")

    /** The one in [file], or null without one. Throws an [IOException] for what is none. */
    fun read(file: File): LevelDat? {
      if (!file.isFile) return null
      val data = Nbt.read(file)[DATA] as? Map<*, *> ?: throw IOException("$file has no data")
      @Suppress("UNCHECKED_CAST") // As it has been read.
      return LevelDat(data as Map<String, Any>)
    }
  }
}
