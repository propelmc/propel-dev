package dev.propelmc.cli.watch

import dev.propelmc.cli.util.Platform
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Polls [roots] (files, or directories with everything below them) and calls [onChange] with the
 * changed paths once nothing has changed for [debounceMs]. Polling, because file events differ
 * across platforms and editors, and a plugin project is small.
 *
 * [roots] is asked on every poll, so a session can follow a `propel.toml` that names other files.
 */
open class FileWatcher(
    private val roots: () -> List<File>,
    private val debounceMs: Long = DEFAULT_DEBOUNCE_MS,
    private val onChange: (List<String>) -> Unit,
) {
  companion object {
    const val DEFAULT_DEBOUNCE_MS = 300L
    private const val POLL_INTERVAL_MS = 100L
    private const val STOP_JOIN_TIMEOUT_MS = 2_000L

    private val IGNORED_DIRS = setOf("build", ".gradle", ".git", ".propel", "node_modules")
    private val IGNORED_SUFFIXES = listOf(".class", ".jar", ".DS_Store")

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

  open fun start() {
    val baseline = snapshot()
    thread =
        Thread({ poll(baseline) }, "file-watcher").apply {
          isDaemon = true
          start()
        }
  }

  open fun stop() {
    stopped.countDown()
    thread?.join(STOP_JOIN_TIMEOUT_MS)
  }

  private fun poll(baseline: Map<String, Stamp>) {
    var last = baseline
    var quietSince = 0L
    val changed = linkedSetOf<String>()
    while (!stopped.await(POLL_INTERVAL_MS, TimeUnit.MILLISECONDS)) {
      val current = snapshot()
      val fresh = diff(last, current)
      last = current
      if (fresh.isNotEmpty()) {
        changed += fresh
        quietSince = System.currentTimeMillis()
      }
      if (changed.isNotEmpty() && System.currentTimeMillis() - quietSince >= debounceMs) {
        val report = changed.toList()
        changed.clear()
        // What is saved meanwhile differs from `last`, so the next poll picks it up.
        onChange(report)
      }
    }
  }

  /** The paths changed, added or deleted between two snapshots. */
  private fun diff(before: Map<String, Stamp>, after: Map<String, Stamp>): Set<String> =
      (before.keys + after.keys).filterTo(linkedSetOf()) { before[it] != after[it] }

  /** Time and size: a save within the clock's resolution usually changes the size. */
  private data class Stamp(val modified: Long, val size: Long)

  private fun snapshot(): Map<String, Stamp> {
    val stamps = HashMap<String, Stamp>()
    for (root in roots()) {
      // A file named as a root is watched whatever it is called.
      root
          .walkTopDown()
          .onEnter { it == root || it.name !in IGNORED_DIRS }
          .filter { it.isFile && (it == root || !isIgnored(it.name)) }
          .forEach {
            stamps[normalizePath(it.absolutePath)] = Stamp(it.lastModified(), it.length())
          }
    }
    return stamps
  }

  private fun isIgnored(name: String): Boolean = IGNORED_SUFFIXES.any(name::endsWith)
}
