package dev.propelmc.companion.sync

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import java.util.zip.CRC32

/**
 * Copies files that the server may be writing to. Each root is taken as it was at one moment, as a
 * database can be several files, and a region file is written in pieces: if anything in the root
 * has changed while it was read, it is read again, and left for the next time if that goes on.
 *
 * Remembers what was in the files that have not been touched since, so that a world is only read
 * once. Used by one thread at a time.
 */
internal class RunningCopy(private val pauseMs: Long = PAUSE_MS) {
  private data class Seen(val size: Long, val time: FileTime)

  private class Known(val seen: Seen, val stamp: FileStamp)

  private val stamps = mutableMapOf<Path, Known>()

  /**
   * What [find] finds, compared to [known]: with a copy in [directory] for each file that differs,
   * and null for one that doesn't. Null in all if the files change all the time. Calls [goOn]
   * before each one, which ends this if it throws.
   */
  fun take(
      known: Map<String, FileStamp>,
      directory: File,
      goOn: () -> Unit,
      find: () -> Found,
  ): Map<String, Path?>? {
    repeat(TRIES) { attempt ->
      if (attempt > 0) Thread.sleep(pauseMs)
      val before = lookAt(find())
      val copies = copy(before, known, File(directory, "$attempt"), goOn)
      if (copies != null && lookAt(find()) == before) return copies
    }
    return null
  }

  private fun lookAt(found: Found): Map<String, Pair<Path, Seen?>> =
      found.files.mapValues { (_, file) -> file to seen(file) }

  private fun seen(file: Path): Seen? =
      try {
        val about = Files.readAttributes(file, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        Seen(about.size(), about.lastModifiedTime())
      } catch (_: NoSuchFileException) {
        null
      }

  /** Null when a file has gone meanwhile. */
  private fun copy(
      files: Map<String, Pair<Path, Seen?>>,
      known: Map<String, FileStamp>,
      directory: File,
      goOn: () -> Unit,
  ): Map<String, Path?>? {
    val copies = linkedMapOf<String, Path?>()
    for ((path, at) in files) {
      goOn()
      val (file, seen) = at
      if (seen == null) return null
      val before = known[path]
      if (before != null && stamps[file]?.takeIf { it.seen == seen }?.stamp == before) {
        copies[path] = null
        continue
      }
      val copy = File(directory, "${copies.size}").toPath()
      val stamp =
          try {
            before?.takeIf { it == Files.newInputStream(file, NOFOLLOW_LINKS).use(::stampOf) }
                ?: copyTo(copy, file)
          } catch (_: NoSuchFileException) {
            return null
          }
      // A clock with coarse steps may not tell one that is written to right after this.
      if (System.currentTimeMillis() - seen.time.toMillis() > SETTLED_MS) {
        stamps[file] = Known(seen, stamp)
      }
      copies[path] = copy.takeIf { stamp != before }
    }
    return copies
  }

  private fun copyTo(copy: Path, file: Path): FileStamp {
    Files.createDirectories(copy.parent)
    val crc = CRC32()
    var size = 0L
    val buffer = ByteArray(BUFFER)
    Files.newInputStream(file, NOFOLLOW_LINKS).use { input ->
      Files.newOutputStream(copy).use { output ->
        while (true) {
          val count = input.read(buffer)
          if (count < 0) break
          output.write(buffer, 0, count)
          crc.update(buffer, 0, count)
          size += count
        }
      }
    }
    return FileStamp(size, crc.value)
  }

  private companion object {
    const val TRIES = 3
    const val PAUSE_MS = 300L
    const val SETTLED_MS = 2_000L
    const val BUFFER = 1 shl 16
  }
}
