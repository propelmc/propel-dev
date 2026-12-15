package dev.propelmc.cli.util

import java.io.Console
import java.io.File
import java.util.Locale

internal object Platform {
  private const val BYTES_PER_GB = 1_073_741_824.0
  private const val BYTES_PER_MB = 1_048_576.0
  private const val BYTES_PER_KB = 1024.0

  val isWindows: Boolean = System.getProperty("os.name", "").lowercase().startsWith("windows")

  /** Whether a person is at both ends: neither input nor output is a pipe or a file. */
  val isTerminal: Boolean = System.console()?.let { isTerminal(it, Console::class.java) } ?: false

  /**
   * Java 22 and later may answer `System.console()` for a pipe as well, and have
   * `Console.isTerminal()` to tell. Java 21, which this is compiled for, has neither.
   */
  internal fun <T : Any> isTerminal(console: T, type: Class<T>): Boolean =
      try {
        type.getMethod("isTerminal").invoke(console) as Boolean
      } catch (_: NoSuchMethodException) {
        true
      }

  /** The bytes in every file under [path], or in [path] itself when it is a file. */
  fun size(path: File): Long = path.walkTopDown().filter { it.isFile }.sumOf { it.length() }

  fun formatSize(bytes: Long): String =
      when {
        bytes >= BYTES_PER_GB -> "%.1f GB".format(Locale.US, bytes / BYTES_PER_GB)
        bytes >= BYTES_PER_MB -> "%.1f MB".format(Locale.US, bytes / BYTES_PER_MB)
        bytes >= BYTES_PER_KB -> "%.1f KB".format(Locale.US, bytes / BYTES_PER_KB)
        else -> "$bytes B"
      }
}
