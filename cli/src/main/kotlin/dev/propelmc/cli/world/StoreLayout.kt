package dev.propelmc.cli.world

import dev.propelmc.cli.sync.SyncPaths
import dev.propelmc.cli.util.replaceFile
import java.io.UncheckedIOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.DirectoryNotEmptyException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.attribute.FileTime
import java.util.stream.Stream
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.copyToRecursively
import kotlin.io.path.deleteRecursively

/**
 * How a project keeps its dev world on disk, with the players, the nether and the end. The server
 * has them in places of their own, as the dev world is not its first one (the companion's
 * `WorldLayout`). Here they make up a level as Minecraft has it, so that it can be given to Propel
 * Box or to a server as it is, and one from there is a dev world.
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
            SyncPaths.NETHER to world.resolve(THE_NETHER),
            SyncPaths.THE_END to world.resolve(THE_END),
            SyncPaths.DIMENSIONS to world.resolve(DIMENSIONS),
        ) + PLAYER_FILES.associate { "${SyncPaths.PLAYERS}/$it" to world.resolve("$PLAYERS/$it") }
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
            SyncPaths.WORLD to world,
            SyncPaths.NETHER to bukkits(store, world).resolve(SyncPaths.NETHER),
            SyncPaths.THE_END to bukkits(store, world).resolve(SyncPaths.THE_END),
        ) +
            PLAYER_FILES.associate {
              "${SyncPaths.PLAYERS}/$it" to world.resolve(if (it == "data") "playerdata" else it)
            }
  },

  /**
   * As up to Propel Dev 0.1, whatever the version: the directory of the dev world has the overworld
   * alone, and the rest is beside it, for all dev worlds together. Nothing is kept so any more.
   */
  SPLIT {
    override fun places(store: Path, world: Path) = mapOf(SyncPaths.WORLD to world) + beside(store)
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

  /** Whether a [world] in this layout has its overworld, and not only what goes with it. */
  fun hasOverworld(world: Path): Boolean =
      hasFiles(if (this == MODERN) world.resolve(OVERWORLD) else world)

  companion object {
    private const val DIMENSIONS = "dimensions"
    private const val OVERWORLD = "$DIMENSIONS/minecraft/overworld"
    private const val THE_NETHER = "$DIMENSIONS/minecraft/the_nether"
    private const val THE_END = "$DIMENSIONS/minecraft/the_end"
    private const val PLAYERS = "players"
    private const val DIM_NETHER = "DIM-1"
    private const val DIM_END = "DIM1"

    /** What a server keeps of each player. Anything else beside these is not the server's. */
    private val PLAYER_FILES = listOf("data", "stats", "advancements")

    /** What a level of [MODERN] has in its own directory. No world has that of its own. */
    private val LEVELS_OWN = setOf(DIMENSIONS, PLAYERS)

    /** What no level from before has. Very old ones have a `players/` too, with other files. */
    private val MODERNS_OWN =
        listOf(OVERWORLD, THE_NETHER, THE_END) + PLAYER_FILES.map { "$PLAYERS/$it" }

    /** The chunks of a world that has them in its own directory, as a level of [MODERN] has not. */
    private const val REGION = "region"

    private const val UNFINISHED = "@moving"

    private fun beside(store: Path): Map<String, Path> =
        mapOf(
            SyncPaths.NETHER to store.resolve("@nether"),
            SyncPaths.THE_END to store.resolve("@the_end"),
        ) +
            PLAYER_FILES.associate {
              "${SyncPaths.PLAYERS}/$it" to store.resolve("@players").resolve(it)
            }

    /** What Bukkit has of the nether and the end of a [world] that is [LEGACY]. */
    fun bukkits(store: Path, world: Path): Path =
        store.resolve("@bukkit").resolve(world.fileName.toString())

    /** The layout of [world], or the one to begin with when there is nothing of it. */
    fun of(store: Path, world: Path): StoreLayout =
        when {
          // Also without its overworld, which somebody may have deleted to have a new one.
          !hasFiles(world.resolve(REGION)) && MODERNS_OWN.any { hasFiles(world.resolve(it)) } ->
              MODERN
          beside(store).values.any(::hasFiles) -> SPLIT
          hasLevelDat(world) -> LEGACY
          hasFiles(world) -> SPLIT
          else -> MODERN
        }

    /** What a [world] in [current] becomes as a delta with these logical paths arrives. */
    fun after(
        current: StoreLayout,
        world: Path,
        changed: Set<String>,
        deleted: List<String>,
    ): StoreLayout {
      val itsLevelDat = "${SyncPaths.WORLD}/${SyncPaths.LEVEL_DAT}"
      return when {
        current == WHOLE -> WHOLE
        itsLevelDat in changed -> LEGACY
        itsLevelDat in deleted || SyncPaths.LEVEL_DAT in changed -> MODERN
        current == SPLIT -> completed(world)
        else -> current
      }
    }

    /** What a [world] that is [SPLIT] is to become. */
    fun completed(world: Path): StoreLayout = if (hasLevelDat(world)) LEGACY else MODERN

    /** Whether [directory] is a world, and not something else that somebody has put there. */
    fun isWorld(directory: Path): Boolean =
        hasLevelDat(directory) || (MODERNS_OWN + REGION).any { hasFiles(directory.resolve(it)) }

    private fun hasLevelDat(world: Path) = Files.isRegularFile(world.resolve(SyncPaths.LEVEL_DAT))

    /** Whether [directory] or one below it has a file that belongs to a world. */
    fun hasFiles(directory: Path): Boolean =
        Files.isDirectory(directory) &&
            walk(directory) { paths ->
              paths.anyMatch {
                !Files.isDirectory(it, NOFOLLOW_LINKS) &&
                    it.fileName.toString() !in SeedWorldTracker.IGNORED
              }
            }

    /** When a file in [world] was last written. That of the directory says little about those. */
    fun lastSaved(world: Path): FileTime =
        walk(world) { paths ->
          paths.filter(Files::isRegularFile).map { Files.getLastModifiedTime(it) }.toList().max()
        }

    /** Has [look] see all that is in [directory], which may be a link. */
    private fun <T> walk(directory: Path, look: (Stream<Path>) -> T): T =
        try {
          Files.walk(directory.toRealPath()).use(look)
        } catch (e: UncheckedIOException) {
          throw e.cause ?: e // Such as a directory that the user may not read.
        }

    /** Deletes what an older Propel Dev has kept for no world in particular. */
    @OptIn(ExperimentalPathApi::class)
    fun deleteBeside(store: Path) = beside(store).values.forEach { it.deleteRecursively() }

    /**
     * Moves what there is of [world] from the places it has in [from] to those in [to]. Whatever
     * stops it in between, doing it again finishes it.
     */
    fun convert(store: Path, world: Path, from: StoreLayout, to: StoreLayout) {
      val targets = to.places(store, world)
      // The overworld goes last, as the others may be in its directory. The chunks of a dimension
      // go after what Bukkit had beside them, so that they replace it.
      val order = compareBy<Map.Entry<String, Path>>({ it.value == world }, { it.key.length })
      for ((prefix, source) in from.places(store, world).entries.sortedWith(order)) {
        // The worlds of plugins stay where they are, as nothing else has a place for them.
        if (prefix == SyncPaths.DIMENSIONS) continue
        // A modern one has the chunks right in the dimension's directory, not in one below it.
        val path =
            if (to == MODERN) prefix.removeSuffix("/$DIM_NETHER").removeSuffix("/$DIM_END")
            else prefix
        val except = if (source == world) LEVELS_OWN else emptySet()
        moveChildren(source, except) { name -> placeIn(targets, "$path/$name") }
        deleteEmpty(source, upTo = store)
      }
    }

    private fun placeIn(places: Map<String, Path>, path: String): Path {
      places[path]?.let {
        return it
      }
      val (prefix, place) = places.entries.first { path.startsWith("${it.key}/") }
      return place.resolve(path.removePrefix("$prefix/"))
    }

    @OptIn(ExperimentalPathApi::class)
    private fun moveChildren(directory: Path, except: Set<String>, place: (String) -> Path) {
      if (!Files.isDirectory(directory)) return
      for (from in Files.list(directory).use { it.toList() }) {
        val name = from.fileName.toString()
        // Left from a move that was cut off. What it is of is whole, here or in its new place.
        if (name.endsWith(UNFINISHED)) from.deleteRecursively()
        else if (name !in except) {
          val to = place(name)
          if (from != to) move(from, to)
        }
      }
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
        Files.move(copy, to, ATOMIC_MOVE, REPLACE_EXISTING)
        // At no time is there half of it under its name, which would then replace the whole one.
        val rest = from.resolveSibling("${from.fileName}$UNFINISHED")
        rest.deleteRecursively()
        Files.move(from, rest, ATOMIC_MOVE)
        rest.deleteRecursively()
      }
    }

    /**
     * Gives the dimensions of a [world] that is [MODERN] what Minecraft has for the whole level.
     * Paper has it for each of them, and only looks there when the world is not its first one. So a
     * world from Minecraft itself would go on with another seed and other game rules. An overworld
     * that is missing gets them too, and is then generated from the level's seed, not the recipe's.
     */
    fun shareLevelData(world: Path) {
      for ((dimension, names) in
          mapOf(
              OVERWORLD to LEVEL_DATA + OVERWORLD_DATA,
              THE_NETHER to LEVEL_DATA,
              THE_END to LEVEL_DATA,
          )) {
        val isGenerated = dimension == OVERWORLD && Files.isRegularFile(world.resolve(LEVEL_SEED))
        if (!isGenerated && !Files.isDirectory(world.resolve(dimension))) continue
        for (name in names) {
          val shared = world.resolve("data/minecraft/$name.dat")
          val its = world.resolve("$dimension/data/minecraft/$name.dat")
          if (Files.isRegularFile(shared) && !Files.exists(its)) {
            replaceFile(its) { Files.copy(shared, it, REPLACE_EXISTING) }
          }
        }
      }
    }

    /** As Paper copies them when it starts with such a level (`VanillaWorldMigration`). */
    private val LEVEL_DATA = listOf("world_gen_settings", "game_rules", "weather", "world_clocks")
    private val OVERWORLD_DATA = listOf("scheduled_events", "wandering_trader")
    private const val LEVEL_SEED = "data/minecraft/world_gen_settings.dat"

    /** Deletes [directory] if it is empty, and then those above it, but never [upTo]. */
    fun deleteEmpty(directory: Path, upTo: Path) {
      var empty = directory
      // A linked world is empty as little as any other, but its link could be deleted.
      while (empty != upTo && empty.startsWith(upTo) && !Files.isSymbolicLink(empty)) {
        try {
          Files.deleteIfExists(empty)
        } catch (_: DirectoryNotEmptyException) {
          return
        }
        empty = empty.parent
      }
    }
  }
}
