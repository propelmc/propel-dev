package dev.propelmc.companion

import dev.propelmc.companion.sync.SyncPaths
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
 * The CLI has the same two tables of how Minecraft itself has a level (its `StoreLayout`).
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

  /**
   * Where Paper has the spawn, the difficulty and the like of the world [name]. Null for one with a
   * `level.dat` of its own, which has them in there.
   */
  fun settingsOf(name: String): File? =
      modern(name)?.let(::settingsIn)?.takeUnless { File(legacy(name), LEVEL_DAT).isFile }

  /** Every place that the UUID of the world [name] can be in from Minecraft 26 on. */
  fun uuidsOf(name: String): List<File> = candidates(name).map { File(it, "$PAPERS/metadata.dat") }

  private fun legacy(name: String) = File(serverRoot, name)

  private fun modern(name: String): File? = dimensions?.let { File(it, keyOf(name)) }

  companion object {
    const val LEVEL_DAT = SyncPaths.LEVEL_DAT
    private const val PAPERS = "data/paper"
    private const val OVERWORLD = "dimensions/minecraft/overworld"
    val PLAYER_FILES = listOf("data", "stats", "advancements")

    /** The same for the world in [directory], from Minecraft 26 on. */
    fun settingsIn(directory: File) = File(directory, "$PAPERS/level_overrides.dat")

    /** The layout of [server], which has to have loaded its default world. */
    fun of(server: Server, serverRoot: File) =
        WorldLayout(serverRoot, server.worlds.first().worldFolder)
  }
}
