package dev.propelmc.companion

import dev.propelmc.companion.host.Dependencies
import java.io.File
import java.io.IOException
import java.io.UncheckedIOException
import java.nio.file.Files
import java.nio.file.Path
import org.bukkit.Server

/**
 * Finds out which plugins change data that nobody keeps: those that have nothing to do with the
 * developer's, or that only a starting server can load. They run in the snapshot already, so the
 * next server has them as they were there.
 */
class UnkeptData(
    private val server: Server,
    private val dependencies: Dependencies,
    private val companion: String,
) {
  private var deployedAt: Long? = null

  /** Everything runs by now. What changes from here on is what somebody has done in this server. */
  fun deployed() {
    deployedAt = System.currentTimeMillis()
  }

  /**
   * Whose data that is in a server for the developer's [plugin], to be looked at on any thread, and
   * the [others] in the server's directory that nobody keeps. Nobody's before the plugin runs. Main
   * thread only.
   */
  fun of(plugin: String, others: Map<String, File>): Look =
      deployedAt?.let { Look(it, directories(plugin), others) } ?: Look(0, emptyMap(), emptyMap())

  /** Who of them has any data, whether or not it changes. Main thread only. */
  fun withData(plugin: String): List<String> =
      directories(plugin).filterValues { !it.list().isNullOrEmpty() }.keys.sorted()

  private fun directories(plugin: String): Map<String, File> {
    val kept = dependencies.names + plugin + companion
    return server.pluginManager.plugins
        .filter { it.name !in kept }
        .associate { it.name to File(server.pluginsFolder, it.name) }
  }

  class Look
  internal constructor(
      private val since: Long,
      private val directories: Map<String, File>,
      private val others: Map<String, File>,
  ) {
    fun changed() = Changed(changedOf(directories), changedOf(others))

    private fun changedOf(files: Map<String, File>): List<String> =
        files.filterValues { hasChanged(it.toPath()) }.keys.toList()

    /** A file that is gone or new changes the time of its directory. */
    private fun hasChanged(directory: Path): Boolean =
        try {
          Files.exists(directory) &&
              Files.find(
                      directory,
                      Int.MAX_VALUE,
                      { _, file -> file.lastModifiedTime().toMillis() > since },
                  )
                  .use { it.findAny().isPresent }
        } catch (_: IOException) {
          true // It went while we looked.
        } catch (_: UncheckedIOException) {
          true
        }
  }

  /** The [plugins] that have changed their data, and the [files] beside it that have changed. */
  class Changed(val plugins: List<String>, val files: List<String>) {
    companion object {
      val NOTHING = Changed(emptyList(), emptyList())
    }
  }
}
