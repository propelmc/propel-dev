package dev.propelmc.companion.host

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

/**
 * How much memory is left in the VM, by the kernel's estimate. The files of the server are in there
 * too. When there is next to none, all of the server is slow, and nothing in its log says why.
 */
internal object FreeMemory {
  private val AVAILABLE = Regex("""MemAvailable:\s+(\d+) kB""")
  private const val KIB_IN_MIB = 1024

  /** In MiB. Null where the kernel does not say it in [about]. */
  fun mib(about: Path = Path.of("/proc/meminfo")): Int? =
      try {
        Files.readAllLines(about).firstNotNullOfOrNull(AVAILABLE::matchEntire)?.let {
          (it.groupValues[1].toLong() / KIB_IN_MIB).toInt()
        }
      } catch (_: IOException) {
        null
      }
}
