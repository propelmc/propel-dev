package dev.propelmc.cli.session

import com.google.gson.Gson
import com.google.gson.JsonParseException
import dev.propelmc.cli.util.replaceFile
import dev.propelmc.cli.util.rethrowInterrupt
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path
import kotlin.io.path.listDirectoryEntries

/**
 * Where on this machine sessions run, for `propel status`: a file in [directory] for each, by the
 * name of its server, with nothing in it but the project's folder. There, the [SessionLock] says
 * whether that is true, and the [SessionRecord] all the rest. **Both are in Propel's module
 * contract.**
 *
 * A session does without where this can't be written. Then it isn't listed.
 */
internal class SessionIndex(private val directory: Path) {
  private class Entry(val project: String?)

  /** For the session that holds the [SessionLock] of [projectDir], until the result is closed. */
  fun add(projectDir: File): AutoCloseable {
    val file = directory.resolve("${ServerHost.nameOf(projectDir)}$SUFFIX")
    try {
      val text = Gson().toJson(Entry(projectDir.canonicalPath))
      replaceFile(file) { Files.writeString(it, text) }
    } catch (e: IOException) {
      e.rethrowInterrupt()
    }
    // Another project may be on a disk that takes its time to answer, or never does.
    Thread({ tidy(projectDir.toPath()) }, THREAD).apply { isDaemon = true }.start()
    return AutoCloseable { delete(file) }
  }

  /**
   * Removes what sessions left that were killed. Not where nobody can tell whether one runs: the
   * folder may only be away for now.
   */
  private fun tidy(own: Path) {
    for (file in files()) {
      try {
        val project = projectOf(file) ?: continue
        // On most systems, whoever closes a file that is locked gives up all locks that they have
        // on it.
        if (!Files.isSameFile(project, own)) {
          SessionLock.whileFree(project.toFile()) { delete(file) }
        }
      } catch (_: IOException) {
        // The folder is away, or somebody else's.
      }
    }
  }

  private fun files(): List<Path> =
      try {
        directory.listDirectoryEntries("*$SUFFIX")
      } catch (_: IOException) {
        emptyList()
      }

  private fun projectOf(file: Path): Path? =
      try {
        val entry = Gson().fromJson(Files.readString(file), Entry::class.java)
        entry?.project?.let(Path::of)?.takeIf(Path::isAbsolute)
      } catch (_: JsonParseException) {
        null
      } catch (_: InvalidPathException) {
        null
      }

  private fun delete(file: Path) {
    try {
      Files.deleteIfExists(file)
    } catch (_: IOException) {
      // It counts for nothing once the project's lock is free.
    }
  }

  companion object {
    const val THREAD = "session-index"
    private const val SUFFIX = ".json"
  }
}
