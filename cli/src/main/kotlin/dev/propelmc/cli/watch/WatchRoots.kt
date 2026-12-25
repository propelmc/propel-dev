package dev.propelmc.cli.watch

import dev.propelmc.cli.config.PluginSource
import dev.propelmc.cli.config.ProjectJars
import dev.propelmc.cli.config.PropelToml
import dev.propelmc.cli.config.ServerSource
import dev.propelmc.cli.gradle.LocalLibraries
import dev.propelmc.cli.gradle.SiblingProject
import dev.propelmc.cli.server.ProjectServers
import java.io.File

/** What a dev session watches in a project: everything a save can change the server through. */
internal object WatchRoots {
  private val BUILD_FILES =
      listOf(
          "build.gradle.kts",
          "build.gradle",
          "settings.gradle.kts",
          "settings.gradle",
          "gradle.properties",
          "gradle/libs.versions.toml",
      )

  /**
   * The sources and the build files of the project and its [siblings], the jars in [libraries], and
   * what the server is made from ([ofServer]). Files that do not exist are listed too: creating one
   * is a change.
   */
  fun of(
      projectDir: File,
      recipe: PropelToml?,
      siblings: List<SiblingProject> = emptyList(),
      libraries: List<LocalLibraries> = emptyList(),
  ): List<WatchRoot> {
    val own = (ofBuild(projectDir) + ofServer(projectDir, recipe)).distinct().map(::WatchRoot)
    val others = siblings.flatMap { project ->
      val files = if (project.onlyScripts) buildFilesOf(project.dir) else ofBuild(project.dir)
      files.map { WatchRoot(it, project.builtSince) }
    }
    val jars = libraries.map { WatchRoot(it.dir, it.builtSince, onlyJars = true) }
    return (own + others + jars).distinctBy { it.file }
  }

  private fun ofBuild(projectDir: File) =
      listOf(File(projectDir, "src").normalize()) + buildFilesOf(projectDir)

  /** A change to one of these can move the build's layout, not just its output. */
  fun buildFilesOf(projectDir: File): List<File> = BUILD_FILES.map {
    File(projectDir, it).normalize()
  }

  /**
   * What a change needs a new base snapshot for: `propel.toml`, `propel.lock`, and every file that
   * [recipe] brings into the server. A directory of plugins is listed with the jars in it, since
   * nothing else in there gets to the server.
   *
   * Not the seed in `[world] path`: the dev world is copied from it once, and a seed that changes
   * later is for the next session to point out.
   */
  fun ofServer(projectDir: File, recipe: PropelToml?): List<File> {
    val jars = ProjectJars(projectDir)
    val plugins =
        (recipe?.plugins.orEmpty() + recipe?.mods.orEmpty())
            .filterIsInstance<PluginSource.Path>()
            .flatMap { jars.inDirectory(it.path) ?: listOf(it.path) }
    val paths =
        recipe?.files.orEmpty().map { it.src } +
            plugins +
            listOfNotNull(
                (recipe?.server?.source as? ServerSource.Jar)?.path,
                recipe?.server?.forwardingSecretFile,
            )
    return (recipeFilesOf(projectDir) + paths.map { File(projectDir, it).normalize() }).distinct()
  }

  /** `propel.toml` and its lock, whether they exist or not. */
  fun recipeFilesOf(projectDir: File): List<File> =
      listOf(PropelToml.FILE_NAME, ProjectServers.LOCK_FILE).map {
        File(projectDir, it).normalize()
      }
}
