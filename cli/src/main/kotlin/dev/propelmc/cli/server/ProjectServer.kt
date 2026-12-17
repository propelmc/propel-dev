package dev.propelmc.cli.server

import dev.propelmc.cli.config.LocalJars
import dev.propelmc.cli.config.ModeSelection
import dev.propelmc.cli.config.PluginDescriptors
import dev.propelmc.cli.config.PluginSource
import dev.propelmc.cli.config.ProjectJars
import dev.propelmc.cli.config.PropelToml
import dev.propelmc.cli.config.RecipeSynthesizer
import dev.propelmc.cli.config.RemoteJar
import dev.propelmc.cli.gradle.ProjectMetadata
import dev.propelmc.cli.propel.BuildProgress
import dev.propelmc.cli.propel.PropelClient
import dev.propelmc.cli.util.rethrowInterrupt
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

/** The server that a project needs, with all that it takes to tell what goes into its snapshot. */
internal class ProjectServer(
    val recipe: PropelToml,
    val metadata: ProjectMetadata,
    val selection: ModeSelection,
    /** The text of the project's `propel.lock`, if it has one. */
    val lock: String?,
    val jars: LocalJars,
)

/** Looks up what a [ProjectServer] is made of. */
internal class ProjectServers(private val projectDir: Path, cache: DevCache) {
  private val remoteJars = RemoteJars(cache)
  private val descriptors = PluginDescriptors()

  /** Has Propel get the jars that are not here. [onProgress] hears when that may take a while. */
  fun get(
      client: PropelClient,
      recipe: PropelToml,
      metadata: ProjectMetadata,
      selection: ModeSelection,
      onProgress: (BuildProgress) -> Unit = {},
  ): ProjectServer {
    val lock = lockOf(projectDir)
    val remote = remote(client, recipe, selection, lock, onProgress)
    return ProjectServer(recipe, metadata, selection, lock, jars(remote))
  }

  /** The published plugins' jars, or none where nobody can tell which they are. */
  private fun remote(
      client: PropelClient,
      recipe: PropelToml,
      selection: ModeSelection,
      lock: String?,
      onProgress: (BuildProgress) -> Unit,
  ): Map<PluginSource.Remote, RemoteJar> {
    if (recipe.plugins.none { it is PluginSource.Remote }) return emptyMap()
    if (!RecipeSynthesizer.dependsOnJars(recipe, selection)) {
      // Then they only tell whether one is the project's own, for which any that were here will do.
      remoteJars.remembered(recipe, lock)?.let {
        return it
      }
    }
    onProgress(BuildProgress(RESOLVE, "looking into the plugins"))
    return remoteJars.get(client, recipe, lock).orEmpty()
  }

  /** The same without asking anybody, or null when that does not tell enough. */
  fun remembered(
      recipe: PropelToml,
      metadata: ProjectMetadata,
      selection: ModeSelection,
  ): ProjectServer? {
    val lock = lockOf(projectDir)
    val remote = remoteJars.remembered(recipe, lock)
    if (remote == null && RecipeSynthesizer.dependsOnJars(recipe, selection)) return null
    return ProjectServer(recipe, metadata, selection, lock, jars(remote.orEmpty()))
  }

  private fun jars(remote: Map<PluginSource.Remote, RemoteJar>) =
      ProjectJars(projectDir.toFile(), remote, descriptors)

  companion object {
    const val LOCK_FILE = "propel.lock"

    /**
     * The text of the project's `propel.lock`, or null without one. Throws a [LocalInputException]
     * when it cannot be read.
     */
    fun lockOf(projectDir: Path): String? {
      val lock = projectDir.resolve(LOCK_FILE)
      if (!Files.isRegularFile(lock)) return null
      return try {
        Files.readString(lock)
      } catch (e: IOException) {
        e.rethrowInterrupt()
        throw LocalInputException("$LOCK_FILE cannot be read: $e")
      }
    }

    /** Propel's own name for the phase in which it finds and downloads what a recipe names. */
    private const val RESOLVE = "resolve"
  }
}
