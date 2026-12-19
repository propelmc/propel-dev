package dev.propelmc.cli.world

import dev.propelmc.cli.sync.SyncPaths
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.copyToRecursively
import kotlin.io.path.deleteRecursively

/**
 * How a project keeps its dev world on disk, with the players, the nether and the end. The server
 * has them in places of their own, as the dev world is not its first one; here they make up a level
 * like any other, so that it can be given to Propel Box or to a server as it is, and one from there
 * is a dev world.
 *
 * Which layout a world has follows from the version of Minecraft that saved it last.
 */
internal enum class StoreLayout {
  /** Since Minecraft 26: every dimension in `dimensions/`, and the players in `players/`. */
  MODERN {
    override fun places(store: Path, world: Path) =
        mapOf(
            SyncPaths.LEVEL_DAT to world.resolve(SyncPaths.LEVEL_DAT),
            SyncPaths.WORLD to world.resolve(OVERWORLD),
            SyncPaths.NETHER to world.resolve("$DIMENSIONS/the_nether"),
            SyncPaths.THE_END to world.resolve("$DIMENSIONS/the_end"),
            SyncPaths.PLAYERS to world.resolve(PLAYERS),
        )
  },

  /**
   * Up to 1.21: the overworld is the level, and the chunks of the others are in it. What Bukkit has
   * beside those, in the worlds of its own that it makes of them, has no place in a level.
   */
  LEGACY {
    override fun places(store: Path, world: Path) =
        mapOf(
            "${SyncPaths.NETHER}/$DIM_NETHER" to world.resolve(DIM_NETHER),
            "${SyncPaths.THE_END}/$DIM_END" to world.resolve(DIM_END),
            "${SyncPaths.PLAYERS}/data" to world.resolve("playerdata"),
            "${SyncPaths.PLAYERS}/stats" to world.resolve("stats"),
            "${SyncPaths.PLAYERS}/advancements" to world.resolve("advancements"),
            SyncPaths.WORLD to world,
            SyncPaths.NETHER to store.resolve(BESIDE_NETHER),
            SyncPaths.THE_END to store.resolve(BESIDE_END),
        )
  },

  /**
   * As up to Propel Dev 0.1, whatever the version: the directory of the dev world has the overworld
   * alone, and the rest is beside it. And as long as there is no world to keep the rest in.
   */
  SPLIT {
    override fun places(store: Path, world: Path) =
        mapOf(
            SyncPaths.WORLD to world,
            SyncPaths.NETHER to store.resolve(BESIDE_NETHER),
            SyncPaths.THE_END to store.resolve(BESIDE_END),
            SyncPaths.PLAYERS to store.resolve(BESIDE_PLAYERS),
        )
  },

  /** In native mode it is the server's own level, and comes and goes as that. */
  WHOLE {
    override fun places(store: Path, world: Path) = mapOf(SyncPaths.WORLD to world)
  };

  /**
   * Where the files with each prefix of a logical path are, for a [world] in the [store]. The first
   * prefix that fits is the one that counts.
   */
  abstract fun places(store: Path, world: Path): Map<String, Path>

  companion object {
    private const val DIMENSIONS = "dimensions/minecraft"
    private const val OVERWORLD = "$DIMENSIONS/overworld"
    private const val PLAYERS = "players"
    private const val DIM_NETHER = "DIM-1"
    private const val DIM_END = "DIM1"
    private const val BESIDE_NETHER = "@nether"
    private const val BESIDE_END = "@the_end"
    private const val BESIDE_PLAYERS = "@players"

    fun of(store: Path, world: Path): StoreLayout {
      fun isThere(path: String) = Files.isDirectory(store.resolve(path))
      return when {
        Files.isDirectory(world.resolve(OVERWORLD)) -> MODERN
        !Files.isRegularFile(world.resolve(SyncPaths.LEVEL_DAT)) -> SPLIT
        isThere(BESIDE_PLAYERS) -> SPLIT
        isThere("$BESIDE_NETHER/$DIM_NETHER") || isThere("$BESIDE_END/$DIM_END") -> SPLIT
        else -> LEGACY
      }
    }

    /** What a world in [current] becomes with files that have the logical [paths]. */
    fun after(current: StoreLayout, paths: Set<String>): StoreLayout =
        when {
          current == WHOLE -> WHOLE
          // No server from before would have taken one that is modern already.
          current == MODERN || SyncPaths.LEVEL_DAT in paths -> MODERN
          "${SyncPaths.WORLD}/${SyncPaths.LEVEL_DAT}" in paths -> LEGACY
          else -> current
        }

    /** What a [world] that is [SPLIT] is to become, or null when there is no world. */
    fun completed(world: Path): StoreLayout? =
        when {
          !Files.isDirectory(world) -> null
          Files.isRegularFile(world.resolve(SyncPaths.LEVEL_DAT)) -> LEGACY
          else -> MODERN
        }

    /**
     * Moves what there is of [world] from the places it has in [from] to those in [to]. Whatever
     * stops it in between, doing it again finishes it.
     */
    fun convert(store: Path, world: Path, from: StoreLayout, to: StoreLayout) {
      val targets = to.places(store, world)
      // The overworld last, as the others may be in its directory. And the chunks of one after what
      // Bukkit had beside them, since they win over that.
      val order = compareBy<Map.Entry<String, Path>>({ it.value == world }, { it.key.length })
      for ((prefix, source) in from.places(store, world).entries.sortedWith(order)) {
        // The directory that the chunks of one are in is gone in the new layout.
        val path = if (to == MODERN) prefix.substringBefore("/DIM") else prefix
        val others = if (source == world) RESERVED else emptySet()
        moveChildren(source, others) { name -> placeIn(targets, "$path/$name") }
      }
    }

    private fun placeIn(places: Map<String, Path>, path: String): Path {
      places[path]?.let {
        return it
      }
      val (prefix, place) = places.entries.first { path.startsWith("${it.key}/") }
      return place.resolve(path.removePrefix("$prefix/"))
    }

    /** What a level of [MODERN] has in its own directory. No world has that of its own. */
    private val RESERVED = setOf("dimensions", PLAYERS)

    private fun moveChildren(directory: Path, except: Set<String>, place: (String) -> Path) {
      if (!Files.isDirectory(directory)) return
      val names = Files.list(directory).use { all -> all.map { "${it.fileName}" }.toList() }
      for (name in names.filter { it !in except && !it.endsWith(UNFINISHED) }) {
        val from = directory.resolve(name)
        val to = place(name)
        if (from != to) move(from, to)
      }
      if (Files.list(directory).use { it.findAny().isEmpty }) Files.delete(directory)
    }

    /** [from] takes the place of [to]. A linked world may be on another disk. */
    @OptIn(ExperimentalPathApi::class)
    private fun move(from: Path, to: Path) {
      Files.createDirectories(to.parent)
      if (Files.isDirectory(to, NOFOLLOW_LINKS)) to.deleteRecursively()
      try {
        Files.move(from, to, ATOMIC_MOVE)
      } catch (_: AtomicMoveNotSupportedException) {
        val copy = to.resolveSibling("${to.fileName}$UNFINISHED")
        copy.deleteRecursively()
        from.copyToRecursively(copy, followLinks = false, overwrite = true)
        Files.move(copy, to, ATOMIC_MOVE)
        from.deleteRecursively()
      }
    }

    private const val UNFINISHED = "@moving"
  }
}
