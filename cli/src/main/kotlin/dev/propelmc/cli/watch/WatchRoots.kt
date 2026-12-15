package dev.propelmc.cli.watch

import dev.propelmc.cli.config.PluginSource
import dev.propelmc.cli.config.ProjectJars
import dev.propelmc.cli.config.PropelToml
import dev.propelmc.cli.config.ServerSource
import dev.propelmc.cli.server.BaseSnapshotPreparer
import java.io.File

/** What a dev session watches in a project: everything a save can change the server through. */
internal object WatchRoots {
  /** A change to one of these can move the build's layout, not just its output. */
  val BUILD_FILES =
      listOf(
          "build.gradle.kts",
          "build.gradle",
          "settings.gradle.kts",
          "settings.gradle",
          "gradle.properties",
          "gradle/libs.versions.toml",
      )

  /**
   * The sources, the build files, and what the server is made from ([ofServer]). Files that do not
   * exist are listed too: creating one is a change.
   */
  fun of(projectDir: File, recipe: PropelToml?): List<File> =
      ((listOf("src") + BUILD_FILES).map { File(projectDir, it).normalize() } +
              ofServer(projectDir, recipe))
          .distinct()

  /**
   * What a change needs a new base snapshot for: `propel.toml`, `propel.lock`, and every file that
   * [recipe] brings into the server. A directory of plugins is listed with the jars in it, since
   * [FileWatcher] passes over any jar that it is not given by name.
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
        listOf(PropelToml.FILE_NAME, BaseSnapshotPreparer.LOCK_FILE) +
            recipe?.files.orEmpty().map { it.src } +
            plugins +
            listOfNotNull(
                (recipe?.server?.source as? ServerSource.Jar)?.path,
                recipe?.server?.forwardingSecretFile,
            )
    return paths.map { File(projectDir, it).normalize() }.distinct()
  }
}
