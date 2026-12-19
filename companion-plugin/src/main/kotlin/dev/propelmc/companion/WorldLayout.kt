package dev.propelmc.companion

import java.io.File
import org.bukkit.Server
import org.bukkit.WorldCreator

/**
 * Where this server keeps its worlds and players. Minecraft 26 moved both:
 *
 * |                   |up to 1.21                |from 26 on                                    |
 * |-------------------|--------------------------|----------------------------------------------|
 * |the world `dev`    |`dev/`, with a `level.dat`|`<level>/dimensions/minecraft/dev/`, with none|
 * |a player's position|`<level>/playerdata/`     |`<level>/players/data/`                       |
 * |statistics         |`<level>/stats/`          |`<level>/players/stats/`                      |
 * |advancements       |`<level>/advancements/`   |`<level>/players/advancements/`               |
 *
 * `<level>` is the default world's directory. Which layout it is, the directory of the loaded
 * default world says ([defaultWorld]), so no version number is compared.
 *
 * A Paper of the new layout still takes a world of the old one: it finds `dev/` in the server's
 * directory when the world is created, and moves it to its new place.
 */
class WorldLayout(
    private val serverRoot: File,
    defaultWorld: File,
    /** A world's directory in the new layout goes by its key: `My World` is `my_world`. */
    private val keyOf: (String) -> String = { WorldCreator(it).key().value() },
) {
  private val overworld = defaultWorld.absoluteFile.normalize()
  private val dimensions: File? = overworld.parentFile.takeIf { overworld.endsWith(OVERWORLD) }

  /** Whether worlds are dimensions of the level, without a `level.dat` of their own. */
  val isModern: Boolean = dimensions != null

  /** `data`, `stats` and `advancements`, and where each is. */
  val players: Map<String, File>
    get() {
      return if (isModern) PLAYER_FILES.associateWith { File(level, "players/$it") }
      else PLAYER_FILES.associateWith { File(level, if (it == "data") "playerdata" else it) }
    }

  /**
   * The default world's level with everything in it: from 26 on the players and the other
   * dimensions too, before that the players only.
   */
  val level: File
    get() = dimensions?.parentFile?.parentFile ?: overworld

  /** Every place the world [name] can be in. */
  fun candidates(name: String): List<File> = listOfNotNull(legacy(name), modern(name))

  /**
   * Where to put a world that has [levelDat], or has not, or null when this server can't use it.
   */
  fun placeFor(name: String, levelDat: Boolean): File? =
      if (levelDat) legacy(name) else modern(name)

  /** Whether there is a world [name] on disk that this server can load. */
  fun hasWorld(name: String): Boolean =
      File(legacy(name), LEVEL_DAT).isFile || modern(name)?.list()?.isNotEmpty() ?: false

  /** Whether the world [name] on disk says itself where its spawn is and how difficult it is. */
  fun hasSettings(name: String): Boolean =
      File(legacy(name), LEVEL_DAT).isFile || modern(name)?.resolve(SETTINGS)?.isFile ?: false

  private fun legacy(name: String) = File(serverRoot, name)

  private fun modern(name: String): File? = dimensions?.let { File(it, keyOf(name)) }

  companion object {
    const val LEVEL_DAT = "level.dat"
    private const val SETTINGS = "data/paper/level_overrides.dat"
    private const val OVERWORLD = "dimensions/minecraft/overworld"
    private val PLAYER_FILES = listOf("data", "stats", "advancements")

    /** The layout of [server], which has to have loaded its default world. */
    fun of(server: Server, serverRoot: File) =
        WorldLayout(serverRoot, server.worlds.first().worldFolder)
  }
}
