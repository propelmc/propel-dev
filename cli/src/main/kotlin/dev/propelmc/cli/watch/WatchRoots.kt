package dev.propelmc.cli.watch

import dev.propelmc.cli.config.PropelToml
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
   * The sources, the build files, `propel.toml`, and the files [recipe] copies into the server.
   * Files that do not exist are listed too: creating one is a change.
   */
  fun of(projectDir: File, recipe: PropelToml?): List<File> {
    val paths =
        listOf("src") +
            BUILD_FILES +
            PropelToml.FILE_NAME +
            recipe?.files.orEmpty().map { it.src } +
            listOfNotNull(recipe?.server?.forwardingSecretFile)
    return paths.map { File(projectDir, it).normalize() }.distinct()
  }
}
