package dev.propelmc.companion.sync

import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path

/** Files of the server by their logical path, in order. */
internal class Found {
  val files = linkedMapOf<String, Path>()

  /** Those that no other system could have, or that are links. */
  val skipped = mutableListOf<String>()

  /** [place] and all that is in it. Nothing if it isn't there. */
  fun add(path: String, place: Path) {
    when {
      !SyncPaths.isSafe(path) -> skipped += path
      Files.isDirectory(place, NOFOLLOW_LINKS) -> addTree(path, place)
      Files.isRegularFile(place, NOFOLLOW_LINKS) -> files[path] = place
      Files.exists(place, NOFOLLOW_LINKS) -> skipped += path // A link or stranger.
    }
  }

  /** What is in [directory], which may be a link itself. */
  fun addTree(path: String, directory: Path) {
    val children =
        try {
          Files.list(directory).use { stream ->
            stream.sorted(Comparator.comparing { it.fileName.toString() }).toList()
          }
        } catch (_: NoSuchFileException) {
          return
        }
    for (child in children) {
      val name = child.fileName.toString()
      if (name !in IGNORED) add("$path/$name", child)
    }
  }

  private companion object {
    /** Says which process has the world open, and nothing about the world. */
    val IGNORED = setOf("session.lock")
  }
}

/** Puts into [bundle] what is not as the CLI [knows][known] it. */
internal class Delta(private val known: Map<String, FileStamp>, private val bundle: BundleWriter) {
  private val seen = mutableSetOf<String>()
  val skipped = mutableListOf<String>()
  var changed = 0
    private set

  fun add(found: Found) {
    skipped += found.skipped
    for ((path, file) in found.files) addFile(path, file)
  }

  private fun addFile(path: String, file: Path) {
    val before = known[path]
    if (before != null && before.size == sizeOf(file)) {
      val stream = openIfPresent(file) ?: return
      if (stream.use(::stampOf) == before) {
        seen += path
        return
      }
    }
    val stream = openIfPresent(file) ?: return
    stream.use { bundle.file(path, it) }
    seen += path
    changed++
  }

  fun add(path: String, content: ByteArray) {
    seen += path
    if (stampOf(content.inputStream()) == known[path]) return
    bundle.file(path, content.inputStream())
    changed++
  }

  /** [path] is as it was, or its new content is in [copy], which is gone after this. */
  fun addCopy(path: String, copy: Path?) {
    seen += path
    if (copy == null) return
    Files.newInputStream(copy).use { bundle.file(path, it) }
    Files.delete(copy)
    changed++
  }

  /** What the CLI has in the roots [covered] and has not come up is gone. Says how many. */
  fun finish(covered: Set<String>): Int {
    val deleted = known.keys.filter { SyncPaths.rootOf(it) in covered } - seen
    deleted.forEach(bundle::deleted)
    bundle.finish()
    return deleted.size
  }

  /** Null if it is gone, which is for [openIfPresent] to find. */
  private fun sizeOf(file: Path): Long? =
      try {
        Files.size(file)
      } catch (_: NoSuchFileException) {
        null
      }

  private fun openIfPresent(file: Path): InputStream? =
      try {
        Files.newInputStream(file, NOFOLLOW_LINKS)
      } catch (_: NoSuchFileException) {
        null
      }
}
