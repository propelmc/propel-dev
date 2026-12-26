package dev.propelmc.cli.util

import java.io.File
import java.nio.file.InvalidPathException
import java.nio.file.Path
import java.util.Locale
import org.jline.terminal.spi.SystemStream
import org.jline.terminal.spi.TerminalProvider

internal object Platform {
  private const val BYTES_PER_GB = 1_073_741_824.0
  private const val BYTES_PER_MB = 1_048_576.0
  private const val BYTES_PER_KB = 1024.0

  /**
   * A system property for a program that is known to have no terminal. To ask, JLine unpacks a
   * library into the temporary folder, which stays there if the program is killed.
   */
  const val NO_TERMINAL = "propel.dev.no-terminal"

  val isWindows: Boolean = System.getProperty("os.name", "").lowercase().startsWith("windows")

  /**
   * Whether a person is at both ends: the input is typed, and stderr, where everything is drawn, is
   * on a screen. Where stdout goes makes no difference.
   */
  val isTerminal: Boolean by lazy { System.getProperty(NO_TERMINAL) == null && areOnTerminal() }

  private fun areOnTerminal(): Boolean =
      try {
        val streams = TerminalProvider.load("jni")
        streams.isSystemStream(SystemStream.Input) && streams.isSystemStream(SystemStream.Error)
      } catch (@Suppress("TooGenericExceptionCaught") _: Throwable) {
        // No library for this system, or no place to put it: then JLine reads no keys either.
        false
      }

  /** [text] as a path, or null for one that no path can be, such as a `"` in it on Windows. */
  fun pathOf(text: String): Path? =
      try {
        Path.of(text)
      } catch (_: InvalidPathException) {
        null
      }

  /**
   * [name] in each directory of the [path] (a `PATH`, split by `;` on Windows and `:` elsewhere),
   * in its order, whether it is there or not. Only absolute directories count: a relative one, such
   * as `.`, would have the working directory decide what runs.
   */
  fun onPath(path: String?, name: String, windows: Boolean = isWindows): Sequence<Path> =
      path
          .orEmpty()
          .split(if (windows) ';' else ':')
          .asSequence()
          .map { it.trim().removeSurrounding("\"") }
          .filter { it.isNotEmpty() }
          .mapNotNull(::pathOf)
          .filter { it.isAbsolute }
          .mapNotNull { dir -> pathOf(name)?.let(dir::resolve) }

  /** The bytes in every file under [path], or in [path] itself when it is a file. */
  fun size(path: File): Long = path.walkTopDown().filter { it.isFile }.sumOf { it.length() }

  fun formatSize(bytes: Long): String =
      when {
        bytes >= BYTES_PER_GB -> "%.1f GiB".format(Locale.US, bytes / BYTES_PER_GB)
        bytes >= BYTES_PER_MB -> "%.1f MiB".format(Locale.US, bytes / BYTES_PER_MB)
        bytes >= BYTES_PER_KB -> "%.1f KiB".format(Locale.US, bytes / BYTES_PER_KB)
        else -> "$bytes B"
      }
}
