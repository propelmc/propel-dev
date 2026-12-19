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
 * .propel/dev-world/@plugins/<plugin>/
 * ```
 *
 * The world is a level like any other server's, with the nether, the end and the players in it.
 * What is where in it says its [StoreLayout].
 *
 * No world can be called `@plugins` or the like: Minecraft allows no `@` in a world's key.
 *
 * A delta is applied as a whole or not at all. It is unpacked and checked beside the state, and a
 * marker written last says that it is complete. Whoever opens the store next finishes one that has
 * its marker and drops one that has not, so being killed at any point loses no world.
 */
internal class DevWorldStore(
    private val stateDir: Path,
    /** Whether the server's whole level is kept, as it is in native mode. */
    private val isWholeLevel: Boolean = false,
) {
  val root: Path = stateDir.resolve(DIRECTORY)
  private val plugins = root.resolve("@plugins")
  private val incoming = root.resolve("@incoming")
  private val gson = Gson()

  init {
    recover()
  }

  fun worldDir(world: String): Path = root.resolve(world)

  private fun layoutOf(world: String): StoreLayout =
      if (isWholeLevel) StoreLayout.WHOLE else StoreLayout.of(root, worldDir(world))

  /**
   * Makes a level of [world] when an older Propel Dev has saved it, which kept the nether, the end
   * and the players beside it. From 26 on it has its `level.dat` once a server has saved it again.
   */
  fun complete(world: String) {
    recover()
    val from = layoutOf(world).takeIf { it == StoreLayout.SPLIT } ?: return
    val to = StoreLayout.completed(worldDir(world)) ?: return
    Files.createDirectories(incoming)
    commit(Commit(world, from = from, to = to))
  }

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
    val places = places(scope, layoutOf(scope.world))
    val taken = places.values.toSet()
    for ((prefix, place) in places) {
      if (Files.isDirectory(place)) files.addTree(prefix, place, taken)
      else if (Files.isRegularFile(place)) files[prefix] = place
    }
    return files
  }

  /** [taken] are the places of their own, which are in no other's tree. */
  private fun MutableMap<String, Path>.addTree(
      prefix: String,
      directory: Path,
      taken: Set<Path> = emptySet(),
  ) {
    Files.list(directory).use { children ->
      for (child in children) {
        val name = child.fileName.toString()
        val path = "$prefix/$name"
        when {
          name in SeedWorldTracker.IGNORED || child in taken -> {}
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

  /** Where what is, by the prefix of its logical path. */
  private fun places(scope: SyncScope, layout: StoreLayout): Map<String, Path> =
      layout.places(root, worldDir(scope.world)) +
          scope.plugins.associate { "${SyncPaths.PLUGINS}/$it" to plugins.resolve(it) } +
          (SyncPaths.OPS to stateDir.resolve(SyncPaths.OPS))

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
    Files.createDirectories(trash)
    for (name in known) {
      Files.move(plugins.resolve(name), trash.resolve(name), ATOMIC_MOVE)
    }
    trash.deleteRecursively()
    return known
  }

  // ── Applying ────────────────────────────────────────────────────────

  /** What the marker of a complete delta says. */
  private data class Commit(
      val world: String = "",
      val plugin: String = "",
      val dependencies: List<String> = emptyList(),
      val deleted: List<String> = emptyList(),
      /** The layout that the world has before the delta, and with it. */
      val from: StoreLayout = StoreLayout.SPLIT,
      val to: StoreLayout = StoreLayout.SPLIT,
  ) {
    val scope
      get() = SyncScope(world, plugin, dependencies)
  }

  /**
   * Unpacks the bundle [input] and puts its files in place. A file outside of [scope], or one that
   * is damaged, fails the whole delta and leaves the state as it was.
   */
  fun apply(scope: SyncScope, input: InputStream): AppliedDelta {
    recover()
    val from = layoutOf(scope.world)
    val staged = scratch("incoming").resolve(FILES).toFile()
    val deleted = mutableListOf<String>()
    val target =
        object : BundleReader.Target {
          override fun open(path: String): OutputStream {
            place(scope, StoreLayout.after(from, setOf(path)), path)
            val file = SyncPaths.resolve(staged, path)
            Files.createDirectories(file.toPath().parent)
            return file.outputStream().buffered()
          }

          override fun deleted(path: String) {
            place(scope, from, path)
            deleted += path
          }
        }
    val changed = BundleReader(input).read(target)
    Files.createDirectories(incoming)
    val to = StoreLayout.after(from, changed.keys)
    commit(Commit(scope.world, scope.plugin, scope.dependencies.toList(), deleted, from, to))
    return AppliedDelta(changed.size, deleted.size, changed.values.sumOf { it.size })
  }

  /** From here on the delta in [incoming] is complete, and takes its place. */
  private fun commit(commit: Commit) {
    mark(commit)
    recover()
  }

  private fun mark(commit: Commit) {
    val marker = incoming.resolve("$COMMIT.tmp")
    Files.writeString(marker, gson.toJson(commit))
    Files.move(marker, incoming.resolve(COMMIT), ATOMIC_MOVE, REPLACE_EXISTING)
  }

  /** Finishes a delta that is complete, and clears away one that is not. */
  @OptIn(ExperimentalPathApi::class)
  private fun recover() {
    val commit = readCommit()
    if (commit != null) {
      // Files first leave, then arrive: a directory may be where a file was.
      for (path in commit.deleted) {
        val file = place(commit.scope, commit.from, path)
        if (Files.isRegularFile(file, NOFOLLOW_LINKS)) deleteWithParents(file)
      }
      if (commit.from != commit.to) {
        StoreLayout.convert(root, worldDir(commit.world), commit.from, commit.to)
        // What arrives may be where in the old layout a file was to leave from.
        mark(commit.copy(deleted = emptyList(), from = commit.to))
      }
      moveInto(commit, incoming.resolve(FILES), "")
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
  private fun moveInto(commit: Commit, directory: Path, prefix: String) {
    if (!Files.isDirectory(directory)) return
    val children = Files.list(directory).use { it.toList() }
    for (child in children) {
      val path = prefix + child.fileName
      if (Files.isDirectory(child)) moveInto(commit, child, "$path/")
      else {
        val target = place(commit.scope, commit.to, path)
        // Whatever is in a directory here, the server has a file in its place.
        if (Files.isDirectory(target, NOFOLLOW_LINKS)) target.deleteRecursively()
        Files.createDirectories(target.parent)
        // Not atomic, as a linked world may be on another disk. The marker is still there.
        Files.move(child, target, REPLACE_EXISTING)
      }
    }
  }

  /** Where in [layout] the logical [path] lives. Refuses one that is not part of [scope]. */
  private fun place(scope: SyncScope, layout: StoreLayout, path: String): Path {
    val places = places(scope, layout)
    if (path in SINGLE_FILES)
        places[path]?.let {
          return it
        }
    val (prefix, place) =
        places.entries.firstOrNull { it.key !in SINGLE_FILES && path.startsWith("${it.key}/") }
            ?: throw WorldException("the server sent \"$path\", which is not part of the dev world")
    return SyncPaths.resolve(place.toFile(), path.removePrefix("$prefix/")).toPath()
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

    /** The logical paths that are a file each. Any other is a directory's, or below one. */
    private val SINGLE_FILES = setOf(SyncPaths.OPS, SyncPaths.LEVEL_DAT)
  }
}
