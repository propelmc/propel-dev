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

  /** The plugin under development, once its build is known. */
  var plugin: ProjectMetadata? = null

  private var known = serverFiles()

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
  }

  /**
   * Whether one of the changed [paths] is a file that the server is made from, and differs from
   * what the last [reload] found. The project's own jar never counts: the session makes it.
   */
  fun concerns(paths: Collection<String>): Boolean {
    val now = serverFiles()
    return paths.any { it in now && now[it] != known[it] }
  }

  /** Whether [path] is a file that the server is made from, or the project's own jar. */
  fun isServerFile(path: String): Boolean =
      WatchRoots.ofServer(projectDir, declared).any { ProjectBuild.pathOf(it) == path }

  /** Time and size of each, 0 for one that does not exist. */
  private fun serverFiles(): Map<String, Pair<Long, Long>> {
    val jars = ProjectJars(projectDir)
    return WatchRoots.ofServer(projectDir, declared)
        .filterNot { file ->
          val path = file.relativeToOrSelf(projectDir).invariantSeparatorsPath
          plugin?.let { jars.isOwnPlugin(path, it) } ?: false
        }
        .associate { ProjectBuild.pathOf(it) to (it.lastModified() to it.length()) }
  }

  fun effective(metadata: ProjectMetadata): PropelToml =
      declared ?: StarterRecipe.recipe(paperVersion(metadata), eula = true)

  /** The metadata knows the api-version only, which for 1.21.11 is 1.21, so it comes second. */
  private fun paperVersion(metadata: ProjectMetadata): String =
      PaperVersionDetector.detect(projectDir)
          ?: metadata.paperApiVersion.takeIf { it.firstOrNull()?.isDigit() == true }
          ?: Versions.PAPER_DEFAULT
}
