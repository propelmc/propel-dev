package dev.propelmc.companion

import dev.propelmc.companion.sync.Nbt
import dev.propelmc.companion.sync.SyncPaths
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.nio.file.Files
import java.util.logging.Level
import java.util.logging.Logger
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
  fun forLevelOf(world: World, kept: LevelDat?): LevelDat {
    val spawn = world.spawnLocation
    val settings = data.compound(SETTINGS) + kept?.data.orEmpty().compound(SETTINGS)
    val changes =
        mapOf(
            NAME to (kept?.data?.get(NAME) ?: world.name),
            TIME to world.gameTime,
            PAPER_DIMENSION to OVERWORLD,
            SPAWN to
                mapOf(
                    DIMENSION to OVERWORLD,
                    POSITION to intArrayOf(spawn.blockX, spawn.blockY, spawn.blockZ),
                    YAW to spawn.yaw,
                    PITCH to spawn.pitch,
                ),
            SETTINGS to
                settings +
                    mapOf(
                        DIFFICULTY to world.difficulty.name.lowercase(),
                        HARDCORE to (if (world.isHardcore) 1 else 0).toByte(),
                    ),
        )
    return LevelDat(data + kept?.data.orEmpty() + data.filterKeys { it in FORMAT } + changes)
  }

  /**
   * Writes [file], which is where Paper has this of each of its worlds, as it does itself when it
   * starts with such a level. Without it the world gets the server's own spawn, difficulty and age.
   */
  private fun writeSettingsTo(file: File, dimension: String) {
    val spawn = data.compound(SPAWN)
    val position = spawn[POSITION] as? IntArray
    // A level has one spawn, in one of its dimensions. In the others Paper looks for one.
    val isHere = (spawn[DIMENSION] ?: OVERWORLD) == dimension && position?.size == AXES
    val settings =
        mapOf(
            SPAWN to
                mapOf(
                    POSITION to (position?.takeIf { isHere } ?: IntArray(AXES)),
                    YAW to (spawn[YAW] as? Float ?: 0f),
                    PITCH to (spawn[PITCH] as? Float ?: 0f),
                ),
            "initialized" to (if (isHere) 1 else 0).toByte(),
            "game_time" to (data[TIME] as? Long ?: 0L),
            "game_type" to (data["GameType"] as? Int ?: 0),
            SETTINGS to DEFAULTS + data.compound(SETTINGS),
        )
    val root = data.filterKeys { it == VERSION } + (SETTINGS_DATA to settings)
    Files.createDirectories(file.toPath().parent)
    file.outputStream().use { Nbt.write(root, it) }
  }

  companion object {
    private const val DATA = "Data"
    private const val VERSION = "DataVersion"
    private const val NAME = "LevelName"
    private const val TIME = "Time"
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
    private const val SETTINGS_DATA = "data"
    private const val AXES = 3
    private val DEFAULTS =
        mapOf(DIFFICULTY to "normal", HARDCORE to 0.toByte(), "locked" to 0.toByte())

    /** What says in which form the rest is, and so has to be from the server that writes it. */
    private val FORMAT =
        setOf(
            VERSION,
            "Version",
            "version",
            "version_history",
            "initialized",
            "Bukkit.Version",
            "ServerBrands",
            "WasModded",
            "LastPlayed",
        )

    private fun Map<String, Any>.compound(name: String): Map<String, Any> {
      @Suppress("UNCHECKED_CAST") // As Nbt has read it.
      return (get(name) as? Map<String, Any>).orEmpty()
    }

    /**
     * Gives a world the settings of the level that it came with, whose file is [kept], unless it
     * has its own in [settings]. From Minecraft 26 on, Paper has a world's spawn, difficulty and
     * age there. A world that has never been in a Paper server has them in the `level.dat` alone.
     */
    fun giveSettings(kept: File, settings: File, logger: Logger, dimension: String = OVERWORLD) {
      if (settings.isFile) return
      try {
        read(kept)?.writeSettingsTo(settings, dimension)
      } catch (e: IOException) {
        logger.log(Level.WARNING, "Could not take the settings of a world from its level.dat", e)
      }
    }

    /** Where a push leaves the one that came with the dev world. */
    fun keptIn(serverRoot: File): File =
        File(serverRoot, "${PropelDevCompanionPlugin.STATE_DIR}/${SyncPaths.LEVEL_DAT}")

    /**
     * The one in [file], or null without one. Throws an [IOException] when it is no `level.dat`.
     */
    fun read(file: File): LevelDat? {
      if (!file.isFile) return null
      val data = Nbt.read(file)[DATA] as? Map<*, *> ?: throw IOException("$file has no data")
      @Suppress("UNCHECKED_CAST") // As it has been read.
      return LevelDat(data as Map<String, Any>)
    }
  }
}
