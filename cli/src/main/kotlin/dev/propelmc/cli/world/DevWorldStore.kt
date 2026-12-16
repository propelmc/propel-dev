package dev.propelmc.cli.world

import com.google.gson.Gson
import com.google.gson.JsonParseException
import dev.propelmc.cli.sync.BundleReader
import dev.propelmc.cli.sync.FileStamp
import dev.propelmc.cli.sync.SyncPaths
import dev.propelmc.cli.sync.stampOf
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.DirectoryNotEmptyException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.TreeMap
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively

/**
 * Whose state is meant: the dev world [world] and the data of the plugin [plugin] and of the
 * [dependencies] it builds on.
 */
internal data class SyncScope(
    val world: String,
    val plugin: String,
    val dependencies: Collection<String> = emptyList(),
) {
  val plugins: Set<String> = dependencies.toSet() + plugin
}

/** What applying a delta changed. */
internal data class AppliedDelta(val changed: Int, val deleted: Int, val bytes: Long)

/**
 * A project's persistent state, between its servers: `.propel/dev-world/` with the world, the
 * nether and the end that go with it, its players and the data of the plugin and of those it builds
 * on, and `.propel/ops.json`.
 *
 * ```
 * .propel/ops.json
 * .propel/dev-world/<world>/
 * .propel/dev-world/@nether/
 * .propel/dev-world/@the_end/
 * .propel/dev-world/@players/{data,stats,advancements}/
 * .propel/dev-world/@plugins/<plugin>/
 * ```
 *
 * No world can be called `@players` or the like: Minecraft allows no `@` in a world's key.
 *
 * A delta is applied as a whole or not at all. It is unpacked and checked beside the state, and a
 * marker written last says that it is complete. Whoever opens the store next finishes one that has
 * its marker and drops one that has not, so being killed at any point loses no world.
 */
internal class DevWorldStore(private val stateDir: Path) {
  val root: Path = stateDir.resolve(DIRECTORY)
  private val plugins = root.resolve("@plugins")
  private val incoming = root.resolve("@incoming")
  private val gson = Gson()

  init {
    recover()
  }

  fun worldDir(world: String): Path = root.resolve(world)

  /** A path for something to prepare out of sight. Nothing is there, whatever was left before. */
  @OptIn(ExperimentalPathApi::class)
  fun scratch(purpose: String): Path {
    val path = root.resolve("@$purpose")
    path.deleteRecursively()
    Files.createDirectories(root)
    return path
  }

  // ── Reading ─────────────────────────────────────────────────────────

  /** Every file of [scope], by its logical path. */
  fun files(scope: SyncScope): Map<String, Path> {
    recover()
    val files = TreeMap<String, Path>()
    for ((prefix, directory) in directories(scope)) {
      if (Files.isDirectory(directory)) files.addTree(prefix, directory)
    }
    val ops = stateDir.resolve(SyncPaths.OPS)
    if (Files.isRegularFile(ops)) files[SyncPaths.OPS] = ops
    return files
  }

  private fun MutableMap<String, Path>.addTree(prefix: String, directory: Path) {
    Files.list(directory).use { children ->
      for (child in children) {
        val name = child.fileName.toString()
        val path = "$prefix/$name"
        when {
          name in SeedWorldTracker.IGNORED -> {}
          Files.isDirectory(child, NOFOLLOW_LINKS) -> addTree(path, child)
          !Files.isRegularFile(child, NOFOLLOW_LINKS) ->
              throw WorldException("$child is neither a file nor a directory; copy its target in")
          !SyncPaths.isSafe(path) ->
              throw WorldException("$child has a name that does not work on every system")
          else -> put(path, child)
        }
      }
    }
  }

  fun manifest(scope: SyncScope): Map<String, FileStamp> =
      files(scope).mapValues { (_, file) -> Files.newInputStream(file).use(::stampOf) }

  private fun directories(scope: SyncScope): Map<String, Path> =
      mapOf(
          SyncPaths.WORLD to worldDir(scope.world),
          SyncPaths.NETHER to root.resolve("@nether"),
          SyncPaths.THE_END to root.resolve("@the_end"),
          SyncPaths.PLAYERS to root.resolve("@players"),
      ) + scope.plugins.associate { "${SyncPaths.PLUGINS}/$it" to plugins.resolve(it) }

  /** Every plugin that there is data of, whoever it was kept for. */
  fun pluginsWithData(): Set<String> {
    recover()
    if (!Files.isDirectory(plugins)) return emptySet()
    return Files.list(plugins).use { children ->
      children.filter(Files::isDirectory).map { it.fileName.toString() }.toList().toSortedSet()
    }
  }

  /** Throws the data of the plugins [names] away, and says whose there was. */
  @OptIn(ExperimentalPathApi::class)
  fun forget(names: Collection<String>): Set<String> {
    val known = pluginsWithData().intersect(names.toSet())
    if (known.isEmpty()) return known
    val trash = scratch("forgotten")
    for (name in known) {
      Files.createDirectories(trash)
      Files.move(plugins.resolve(name), trash.resolve(name), ATOMIC_MOVE)
    }
    trash.deleteRecursively()
    return known
  }

  // ── Applying ────────────────────────────────────────────────────────

  /** What the marker of a complete delta says. */
  private class Commit(
      val world: String = "",
      val plugin: String = "",
      val dependencies: List<String> = emptyList(),
      val deleted: List<String> = emptyList(),
  )

  /**
   * Unpacks the bundle [input] and puts its files in place. A file outside of [scope], or one that
   * is damaged, fails the whole delta and leaves the state as it was.
   */
  fun apply(scope: SyncScope, input: InputStream): AppliedDelta {
    recover()
    val staging = scratch("incoming")
    val staged = staging.resolve(FILES).toFile()
    val deleted = mutableListOf<String>()
    val target =
        object : BundleReader.Target {
          override fun open(path: String): OutputStream {
            place(scope, path)
            val file = SyncPaths.resolve(staged, path)
            Files.createDirectories(file.toPath().parent)
            return file.outputStream().buffered()
          }

          override fun deleted(path: String) {
            place(scope, path)
            deleted += path
          }
        }
    val changed = BundleReader(input).read(target)
    Files.createDirectories(staging)
    val marker = staging.resolve("$COMMIT.tmp")
    Files.writeString(
        marker,
        gson.toJson(Commit(scope.world, scope.plugin, scope.dependencies.toList(), deleted)),
    )
    Files.move(marker, staging.resolve(COMMIT), ATOMIC_MOVE)
    recover()
    return AppliedDelta(changed.size, deleted.size, changed.values.sumOf { it.size })
  }

  /** Finishes a delta that is complete, and clears away one that is not. */
  @OptIn(ExperimentalPathApi::class)
  private fun recover() {
    val commit = readCommit()
    if (commit != null) {
      val scope = SyncScope(commit.world, commit.plugin, commit.dependencies)
      // Files first leave, then arrive: a directory may be where a file was.
      for (path in commit.deleted) {
        val file = place(scope, path)
        if (Files.isRegularFile(file, NOFOLLOW_LINKS)) deleteWithParents(file)
      }
      moveInto(scope, incoming.resolve(FILES), "")
    }
    if (Files.exists(incoming)) incoming.deleteRecursively()
  }

  private fun readCommit(): Commit? =
      try {
        gson.fromJson(Files.readString(incoming.resolve(COMMIT)), Commit::class.java)
      } catch (_: NoSuchFileException) {
        null
      } catch (_: JsonParseException) {
        null // It is written as a whole, so this is none of ours.
      }

  @OptIn(ExperimentalPathApi::class)
  private fun moveInto(scope: SyncScope, directory: Path, prefix: String) {
    if (!Files.isDirectory(directory)) return
    val children = Files.list(directory).use { it.toList() }
    for (child in children) {
      val path = prefix + child.fileName
      if (Files.isDirectory(child)) moveInto(scope, child, "$path/")
      else {
        val target = place(scope, path)
        // Whatever is in a directory here, the server has a file in its place.
        if (Files.isDirectory(target, NOFOLLOW_LINKS)) target.deleteRecursively()
        Files.createDirectories(target.parent)
        // Not atomic, as a linked world may be on another disk. The marker is still there.
        Files.move(child, target, REPLACE_EXISTING)
      }
    }
  }

  /** Where the logical [path] lives. Refuses one that is not part of [scope]. */
  private fun place(scope: SyncScope, path: String): Path {
    if (path == SyncPaths.OPS) return stateDir.resolve(SyncPaths.OPS)
    val (prefix, directory) =
        directories(scope).entries.firstOrNull { path.startsWith("${it.key}/") }
            ?: throw WorldException("the server sent \"$path\", which is not part of the dev world")
    return SyncPaths.resolve(directory.toFile(), path.removePrefix("$prefix/")).toPath()
  }

  /** Deletes [file] and the directories that it leaves empty, so that none is sent on forever. */
  private fun deleteWithParents(file: Path) {
    Files.delete(file)
    var parent = file.parent
    while (parent != root && parent.startsWith(root)) {
      try {
        Files.delete(parent)
      } catch (_: DirectoryNotEmptyException) {
        return
      }
      parent = parent.parent
    }
  }

  companion object {
    const val DIRECTORY = "dev-world"
    private const val FILES = "files"
    private const val COMMIT = "COMMIT"
  }
}
