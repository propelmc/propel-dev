package dev.propelmc.cli.watch

import dev.propelmc.cli.util.Platform
import java.io.File
import java.io.IOException
import java.nio.file.FileVisitOption
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import java.util.EnumSet
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * A [file] to watch, or a directory with everything below it, or with [onlyJars] with the jars that
 * are directly in it. One that joins a watch is a change with all that is in it, but for what was
 * last modified before [knownUntil]. What was deleted since then shows in the directory that it was
 * in, so that is reported.
 */
data class WatchRoot(val file: File, val knownUntil: Long = 0, val onlyJars: Boolean = false)

/**
 * What tells one state of a file from the next: its time, as fine as the system has it, its size,
 * and which file it is. Two saves can be less than a millisecond apart, with a look between them,
 * and some systems only keep whole seconds. Most editors put a new file in the place of the old
 * one, which [key] tells wherever there is one.
 */
internal data class FileStamp(val modified: FileTime, val size: Long, val key: Any?) {
  constructor(
      attributes: BasicFileAttributes
  ) : this(attributes.lastModifiedTime(), attributes.size(), attributes.fileKey())

  companion object {
    /** Null when there is no such file, or none that can be read. */
    fun of(file: File): FileStamp? =
        try {
          FileStamp(Files.readAttributes(file.toPath(), BasicFileAttributes::class.java))
        } catch (_: IOException) {
          null
        } catch (_: InvalidPathException) {
          null // No file of this system can be called that.
        }
  }
}

/**
 * Polls [roots] and calls [onChange] with the changed paths once nothing has changed for
 * [debounceMs]. Polling, because file events differ across platforms and editors, and a plugin
 * project is small. In a build of many projects it looks less often, so that it never takes more
 * than a tenth of one CPU. Whoever cannot wait for that has it [lookNow].
 *
 * [roots] is asked on every poll, so a session can follow a `propel.toml` that names other files,
 * and a build that turns out to be of more than one project.
 */
open class FileWatcher(
    private val roots: () -> List<WatchRoot>,
    private val debounceMs: Long = DEFAULT_DEBOUNCE_MS,
    private val onChange: (List<String>) -> Unit,
) {
  companion object {
    const val DEFAULT_DEBOUNCE_MS = 300L
    private const val POLL_INTERVAL_MS = 100L
    private const val PAUSE_PER_LOOK = 9
    private const val STOP_JOIN_TIMEOUT_MS = 2_000L

    /** Not `build`, as a package may be called that: what Gradle makes is below no root. */
    private val IGNORED_DIRS = setOf(".gradle", ".git", ".propel", "node_modules")
    private const val IGNORED_FILE = ".DS_Store"
    private const val JAR = ".jar"

    /**
     * A path as [FileWatcher] reports it. Compare anything with a reported path through this:
     * Windows paths are lowercased, where a mismatch in case would silently miss a change.
     */
    fun normalizePath(path: String): String = if (Platform.isWindows) path.lowercase() else path

    /** The path that [file] is reported by. */
    fun pathOf(file: File): String = normalizePath(file.absoluteFile.normalize().path)
  }

  private val stopped = CountDownLatch(1)
  private var thread: Thread? = null

  /** What the last look found, and what has changed since the last report. */
  private var last = Snapshot(emptyMap())
  private val changed = linkedSetOf<String>()
  private var quietSince = 0L

  open fun start() {
    last = snapshot()
    thread =
        Thread(::poll, "file-watcher").apply {
          isDaemon = true
          start()
        }
  }

  open fun stop() {
    stopped.countDown()
    thread?.join(STOP_JOIN_TIMEOUT_MS)
  }

  private fun poll() {
    var pause = POLL_INTERVAL_MS
    while (!stopped.await(pause, TimeUnit.MILLISECONDS)) {
      val began = System.nanoTime()
      look(debounceMs)
      val took = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - began)
      pause = maxOf(POLL_INTERVAL_MS, took * PAUSE_PER_LOOK)
    }
  }

  /**
   * Looks at everything once more, from any thread. Whatever was saved before this was called has
   * been reported when it returns, without a wait for more.
   */
  fun lookNow() = look(quietMs = 0)

  /** One look at a time, as each goes by what the one before it has seen. */
  @Synchronized
  private fun look(quietMs: Long) {
    val current = snapshot()
    val fresh = diff(last, current)
    last = current
    if (fresh.isNotEmpty()) {
      changed += fresh
      quietSince = System.currentTimeMillis()
    }
    if (changed.isEmpty() || System.currentTimeMillis() - quietSince < quietMs) return
    val report = changed.toList()
    changed.clear()
    // What is saved meanwhile differs from `last`, so the next look picks it up.
    onChange(report)
  }

  /** The paths changed, added or deleted between two snapshots. */
  private fun diff(before: Snapshot, after: Snapshot): Set<String> {
    val paths = before.files.keys + after.files.keys
    val changed = paths.filterTo(linkedSetOf()) { before.files[it] != after.files[it] }
    val watched = before.byRoot.keys.mapTo(mutableSetOf()) { it.file }
    for ((root, found) in after.byRoot) {
      if (root.file in watched) continue
      changed -=
          found.files.filterValues { it.modified.toMillis() < root.knownUntil }.keys -
              before.files.keys
      changed += found.touched
    }
    return changed
  }

  /** What is in a root: its [files], and the directories that are newer than it is known for. */
  private class Found(val files: Map<String, FileStamp>, val touched: List<String>)

  private class Snapshot(val byRoot: Map<WatchRoot, Found>) {
    val files: Map<String, FileStamp> =
        HashMap<String, FileStamp>().apply { byRoot.values.forEach { putAll(it.files) } }
  }

  private fun snapshot() = Snapshot(roots().associateWith { Look(it).found() })

  /** One look at everything in [root], which the walk tells the times and sizes of as it goes. */
  private class Look(private val root: WatchRoot) : SimpleFileVisitor<Path>() {
    private val start by lazy { root.file.absoluteFile.toPath() }
    private val files = HashMap<String, FileStamp>()
    private val touched = mutableListOf<String>()

    fun found(): Found {
      try {
        val links = EnumSet.of(FileVisitOption.FOLLOW_LINKS)
        Files.walkFileTree(start, links, if (root.onlyJars) 1 else Int.MAX_VALUE, this)
      } catch (_: InvalidPathException) {
        // No file of this system can be called that, so there is none.
      }
      return Found(files, touched)
    }

    override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
      if (dir.fileName?.toString() in IGNORED_DIRS && dir != start) {
        return FileVisitResult.SKIP_SUBTREE
      }
      if (root.knownUntil in 1..attrs.lastModifiedTime().toMillis()) {
        touched += normalizePath(dir.toString())
      }
      return FileVisitResult.CONTINUE
    }

    override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
      // A file named as a root is watched whatever it is called.
      if (attrs.isRegularFile && (isWatched(file.fileName.toString()) || file == start)) {
        files[normalizePath(file.toString())] = FileStamp(attrs)
      }
      return FileVisitResult.CONTINUE
    }

    private fun isWatched(name: String) =
        if (root.onlyJars) name.endsWith(JAR, ignoreCase = true) else name != IGNORED_FILE

    /** It is not there, or not any more, or nobody may read it: nothing to watch. */
    override fun visitFileFailed(file: Path, exc: IOException) = FileVisitResult.CONTINUE

    override fun postVisitDirectory(dir: Path, exc: IOException?) = FileVisitResult.CONTINUE
  }
}
