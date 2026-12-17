package dev.propelmc.companion.sync

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/**
 * Unpacks [bundle] into the directory [into], where nothing uses the files yet, and returns what
 * each held. [requirePlace] throws for a path that the server has no place for.
 */
internal fun unpackBundle(
    bundle: InputStream,
    into: File,
    requirePlace: (String) -> Unit,
): Map<String, FileStamp> {
  val target =
      object : BundleReader.Target {
        override fun open(path: String): OutputStream {
          requirePlace(path)
          val file = SyncPaths.resolve(into, path)
          file.parentFile.mkdirs()
          return file.outputStream()
        }

        override fun deleted(path: String) =
            throw IOException("this bundle deletes nothing, but names \"$path\"")
      }
  return BundleReader(bundle).read(target)
}

/** What went wrong with files from the CLI, for its user. */
internal fun messageOf(problem: Throwable): String =
    if (problem is IOException) problem.message ?: problem.javaClass.simpleName
    else "${problem.javaClass.simpleName}: ${problem.message}"
