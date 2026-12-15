package dev.propelmc.cli.session

import dev.propelmc.cli.Versions
import dev.propelmc.cli.commands.CleanCommand
import dev.propelmc.cli.commands.StarterRecipe
import dev.propelmc.cli.config.ProjectJars
import dev.propelmc.cli.config.PropelToml
import dev.propelmc.cli.config.PropelTomlException
import dev.propelmc.cli.config.PropelTomlReader
import dev.propelmc.cli.config.isOwnPlugin
import dev.propelmc.cli.gradle.PaperVersionDetector
import dev.propelmc.cli.gradle.ProjectMetadata
import dev.propelmc.cli.watch.FileWatcher
import dev.propelmc.cli.watch.WatchRoots
import java.io.File
import java.io.IOException

/**
 * Remembers that somebody has accepted the Minecraft EULA for a project without a `propel.toml`,
 * where `eula = true` would say so.
 */
internal object EulaRecord {
  private const val FILE = "eula"
  private const val ACCEPTED = "accepted"

  fun isAccepted(projectDir: File): Boolean =
      try {
        file(projectDir).readText().trim() == ACCEPTED
      } catch (_: IOException) {
        false
      }

  fun accept(projectDir: File) {
    val file = file(projectDir)
    file.parentFile.mkdirs()
    file.writeText("$ACCEPTED\n")
  }

  private fun file(projectDir: File) = File(projectDir, "${CleanCommand.STATE_DIR}/$FILE")
}

/**
 * The recipe the session runs: the project's `propel.toml`, or the one that `propel dev init` would
 * write, as long as there is none.
 */
internal class ProjectRecipe(private val projectDir: File, initial: PropelToml?) {
  /** What the file says, or null without one. Any thread may read it. */
  @Volatile
  var declared: PropelToml? = initial
    private set

  /** The plugin under development, once its build is known. Its own jars are nobody's change. */
  var plugin: ProjectMetadata? = null
    set(value) {
      val isNews = field?.pluginName != value?.pluginName || field?.jarPath != value?.jarPath
      field = value
      if (isNews) noteOwnJars(known)
    }

  private data class ServerFile(val file: File, val modified: Long, val size: Long)

  /** What the last [reload] found, by the path that the watcher reports each file by. */
  private var known = serverFiles()
  private val ownJars = mutableSetOf<String>()

  /**
   * Reads the file again. Throws a [PropelTomlException] and keeps the recipe as it was when Propel
   * would refuse it, or when the EULA is no longer accepted.
   */
  fun reload() {
    val recipe = PropelTomlReader.readProject(projectDir)
    if (recipe?.server?.eula == false) {
      throw PropelTomlException(
          PropelToml.FILE_NAME,
          listOf("server.eula: the Minecraft EULA is not accepted"),
      )
    }
    if (recipe == null && !EulaRecord.isAccepted(projectDir)) {
      throw PropelTomlException(
          PropelToml.FILE_NAME,
          listOf("the file is gone, and with it the accepted Minecraft EULA"),
      )
    }
    declared = recipe
    known = serverFiles()
    noteOwnJars(known)
  }

  /** What a batch of changes is about. */
  class Sorted(
      /** Whether a file that the server is made from is another one than at the last [reload]. */
      val changesServer: Boolean,
      /** The files that are none of the server's: the plugin's sources and its build. */
      val ofPlugin: List<String>,
  )

  /**
   * Sorts the changed [paths]. The project's own jar counts for nothing, as the session makes it.
   * One that is gone from a directory of plugins counts like any other change.
   */
  fun sort(paths: Collection<String>): Sorted {
    val now = serverFiles()
    val (ofServer, ofPlugin) = paths.partition { it in now || it in known || it in ownJars }
    noteOwnJars(now.filterKeys { it in ofServer })
    return Sorted(ofServer.any { it !in ownJars && now[it] != known[it] }, ofPlugin)
  }

  private fun noteOwnJars(files: Map<String, ServerFile>) {
    val plugin = plugin ?: return
    val jars = ProjectJars(projectDir)
    ownJars +=
        files
            .filterValues {
              val path = it.file.relativeToOrSelf(projectDir).invariantSeparatorsPath
              jars.isOwnPlugin(path, plugin)
            }
            .keys
  }

  /** Each with its time and size, which are 0 for one that does not exist. */
  private fun serverFiles(): Map<String, ServerFile> =
      WatchRoots.ofServer(projectDir, declared).associate {
        FileWatcher.pathOf(it) to ServerFile(it, it.lastModified(), it.length())
      }

  fun effective(metadata: ProjectMetadata): PropelToml =
      declared ?: StarterRecipe.recipe(paperVersion(metadata), eula = true)

  /** The metadata knows the api-version only, which for 1.21.11 is 1.21, so it comes second. */
  private fun paperVersion(metadata: ProjectMetadata): String =
      PaperVersionDetector.detect(projectDir)
          ?: metadata.paperApiVersion.takeIf { it.firstOrNull()?.isDigit() == true }
          ?: Versions.PAPER_DEFAULT
}
