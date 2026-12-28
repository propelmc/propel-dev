package dev.propelmc.cli.world

import com.google.gson.Gson
import com.google.gson.JsonParseException
import dev.propelmc.cli.sync.BundleReader
import dev.propelmc.cli.sync.FileStamp
import dev.propelmc.cli.sync.SyncPaths
import dev.propelmc.cli.sync.stampOf
import dev.propelmc.cli.util.replaceFile
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import java.util.TreeMap
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively

/**
 * Whose state is meant: the dev world [world] and the data of the plugin [plugin] and of the
 * [dependencies], which start with it.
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
 * nether and the end that go with it, its players and the data of the plugin and of those that
 * start with it, and `.propel/ops.json`.
 *
 * ```
 * .propel/ops.json
 * .propel/dev-world/<world>/
 * .propel/dev-world/@plugins/<plugin>/
 * .propel/dev-world/@server/<entry of the server's directory>
 * ```
 *
 * The world is a level like any other server's, with the nether, the end and the players in it. Its
 * [StoreLayout] says what is where in it.
 *
 * No world can be called `@plugins` or the like: Minecraft allows no `@` in a world's key.
 *
 * A delta is applied as a whole or not at all. It is unpacked and checked beside the state, and a
 * marker written last says that it is complete. Whoever opens the store next finishes one that has
 * its marker and drops one that has not, so being killed at any point loses no world.
 */
internal class DevWorldStore(
    val stateDir: Path,
    /** Whether the server's whole level is kept, as it is in native mode. */
    private val isWholeLevel: Boolean = false,
) {
  val root: Path = stateDir.resolve(DIRECTORY)
  private val plugins = root.resolve("@plugins")
  private val server = root.resolve("@server")
  private val incoming = root.resolve("@incoming")
  private val gson = Gson()

  init {
    recover()
  }

  fun worldDir(world: String): Path = root.resolve(world)

  /** Whether there is anything of [world]. A directory that somebody has emptied is none. */
  fun hasWorld(world: String): Boolean = StoreLayout.hasFiles(worldDir(world))

  /** Whether the overworld of [world] is there. Without it the server is to generate one. */
  fun hasOverworld(world: String): Boolean = layoutOf(world).hasOverworld(worldDir(world))

  private fun layoutOf(world: String): StoreLayout =
      if (isWholeLevel) StoreLayout.WHOLE else StoreLayout.of(root, worldDir(world))

  /**
   * Makes a level of [world] when an older Propel Dev has saved it, which kept the nether, the end
   * and the players beside it, for whichever world the project had. When [world] is a new one, they
   * go with the one that they are from. A world since 26 has its `level.dat` once a server has
   * saved it again.
   */
  @OptIn(ExperimentalPathApi::class)
  fun complete(world: String) {
    recover()
    if (isWholeLevel) return
    if (!hasWorld(world)) StoreLayout.bukkits(root, worldDir(world)).deleteRecursively()
    val owner = if (hasWorld(world)) world else lastWorld() ?: return
    if (layoutOf(owner) == StoreLayout.SPLIT) {
      commit(Commit(owner, to = StoreLayout.completed(worldDir(owner))))
    }
    if (layoutOf(owner) == StoreLayout.MODERN) StoreLayout.shareLevelData(worldDir(owner))
  }

  /** The world that was played in last. */
  private fun lastWorld(): String? {
    if (!Files.isDirectory(root)) return null
    return Files.list(root).use { children ->
      children
          .filter { !it.fileName.toString().startsWith("@") && StoreLayout.isWorld(it) }
          .toList()
          .maxByOrNull(StoreLayout::lastSaved)
          ?.fileName
          ?.toString()
    }
  }

  /** Puts the world in [directory] here as [world], which is not there yet. */
  @OptIn(ExperimentalPathApi::class)
  fun start(world: String, directory: Path) {
    val target = worldDir(world)
    if (Files.isSymbolicLink(target)) {
      throw WorldException(
          "$target is a link to an empty directory; copy the world there yourself, or delete the link"
      )
    }
    // Players and a nether that are left are from a world that somebody has deleted.
    StoreLayout.deleteBeside(root)
    // Empty, or with what a desktop leaves in it.
    target.deleteRecursively()
    Files.move(directory, target, ATOMIC_MOVE)
    complete(world)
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

  /** Leaves out those [taken]: they have a prefix of their own, and would be in it twice. */
  private fun MutableMap<String, Path>.addTree(prefix: String, directory: Path, taken: Set<Path>) {
    Files.list(directory).use { children ->
      for (child in children) {
        val name = child.fileName.toString()
        val path = "$prefix/$name"
        when {
          name in SeedWorldTracker.IGNORED || child in taken -> {}
          Files.isDirectory(child, NOFOLLOW_LINKS) -> addTree(path, child, taken)
          !Files.isRegularFile(child, NOFOLLOW_LINKS) ->
              throw WorldException("$child is neither a file nor a directory; copy its target in")
          !SyncPaths.isSafe(path) ->
              throw WorldException("$child has a name that does not work on every system")
          else -> put(path, child)
        }
      }
    }
  }

  /** A file by how it looks from outside, and what it held then. */
  private class Read(val size: Long, val time: FileTime, val stamp: FileStamp) {
    /** A clock with coarse steps may not tell a file that is written to right after this. */
    val isSettled = System.currentTimeMillis() - time.toMillis() > SETTLED_MS
  }

  /** What the last [manifest] has read. */
  private var lastRead = emptyMap<Path, Read>()

  /**
   * What every file of [scope] holds. Unless it is to [reread all][rereadAll], one that looks as it
   * did the last time holds what it held then.
   */
  fun manifest(scope: SyncScope, rereadAll: Boolean = true): Map<String, FileStamp> {
    val files = files(scope)
    val before = if (rereadAll) emptyMap() else lastRead
    lastRead = files.values.associateWith { read(it, before[it]) }
    return files.mapValues { (_, file) -> lastRead.getValue(file).stamp }
  }

  private fun read(file: Path, before: Read?): Read {
    val looks = Files.readAttributes(file, BasicFileAttributes::class.java)
    val (size, time) = looks.size() to looks.lastModifiedTime()
    if (before?.isSettled == true && before.size == size && before.time == time) return before
    return Read(size, time, Files.newInputStream(file).use(::stampOf))
  }

  /** Where everything of [scope] is, by the prefix of its logical path. */
  private fun places(scope: SyncScope, layout: StoreLayout): Map<String, Path> =
      layout.places(root, worldDir(scope.world)) +
          scope.plugins.associate { "${SyncPaths.PLUGINS}/$it" to plugins.resolve(it) } +
          (SyncPaths.SERVER to server) +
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
      /**
       * The layout that the world has before the delta, and with it. Missing in what an older
       * Propel Dev has written, which had only this one.
       */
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
    complete(scope.world)
    val from = layoutOf(scope.world)
    // Which layout the world gets is known once all is here. This one has a place for everything.
    val any = if (from == StoreLayout.WHOLE) from else StoreLayout.MODERN
    val staged = scratch("incoming").resolve(FILES).toFile()
    val deleted = mutableListOf<String>()
    val target =
        object : BundleReader.Target {
          override fun open(path: String): OutputStream {
            requirePlace(scope, any, path)
            val file = SyncPaths.resolve(staged, path)
            Files.createDirectories(file.toPath().parent)
            return file.outputStream().buffered()
          }

          override fun deleted(path: String) {
            requirePlace(scope, from, path)
            deleted += path
          }
        }
    val changed = BundleReader(input).read(target)
    val to = StoreLayout.after(from, worldDir(scope.world), changed.keys, deleted)
    // From the marker on there is no way back.
    changed.keys.forEach { requirePlace(scope, to, it) }
    commit(Commit(scope.world, scope.plugin, scope.dependencies.toList(), deleted, from, to))
    return AppliedDelta(changed.size, deleted.size, changed.values.sumOf { it.size })
  }

  /** From here on the delta in [incoming] is complete, and takes its place. */
  private fun commit(commit: Commit) {
    mark(commit)
    recover()
  }

  private fun mark(commit: Commit) =
      replaceFile(incoming.resolve(COMMIT)) { Files.writeString(it, gson.toJson(commit)) }

  /** Finishes a delta that is complete, and clears away one that is not. */
  @OptIn(ExperimentalPathApi::class)
  private fun recover() {
    val commit = readCommit()
    if (commit != null) {
      // Files first leave, then arrive: a directory may be where a file was.
      for (path in commit.deleted) {
        val file = place(commit.scope, commit.from, path)
        if (Files.isRegularFile(file, NOFOLLOW_LINKS)) {
          Files.delete(file)
          // An empty directory would be sent on forever.
          StoreLayout.deleteEmpty(file.parent, upTo = root)
        }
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

  /** Fails for a [path] that [place] refuses. */
  private fun requirePlace(scope: SyncScope, layout: StoreLayout, path: String) {
    place(scope, layout, path)
  }

  /** Where in [layout] the logical [path] lives. Refuses one that is not part of [scope]. */
  private fun place(scope: SyncScope, layout: StoreLayout, path: String): Path {
    val places = places(scope, layout)
    val single = places[path].takeIf { path in SINGLE_FILES }
    if (single != null) return single
    val (prefix, place) =
        places.entries.firstOrNull { it.key !in SINGLE_FILES && path.startsWith("${it.key}/") }
            ?: throw WorldException("the server sent \"$path\", which is not part of the dev world")
    return SyncPaths.resolve(place.toFile(), path.removePrefix("$prefix/")).toPath()
  }

  companion object {
    const val DIRECTORY = "dev-world"
    private const val SETTLED_MS = 2_000L
    private const val FILES = "files"
    private const val COMMIT = "COMMIT"

    /** The logical paths that are a file each. Any other is a directory's, or below one. */
    private val SINGLE_FILES = setOf(SyncPaths.OPS, SyncPaths.LEVEL_DAT)
  }
}
