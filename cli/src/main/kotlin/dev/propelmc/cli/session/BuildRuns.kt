package dev.propelmc.cli.session

import dev.propelmc.cli.gradle.MetadataResult
import dev.propelmc.cli.ui.TerminalUI

/**
 * Runs the project's [build] for a round, and finds what that has made of the server's files.
 *
 * Gradle runs once more if one of them was saved meanwhile. The plugin may be compiled against it
 * too, such as the library of another plugin, and nobody can tell which one Gradle has seen. Never
 * a third time: it may be a task that writes the file.
 */
internal class BuildRuns(
    private val ui: TerminalUI,
    private val build: ProjectBuild,
    private val recipe: ProjectRecipe,
) {
  /** What Gradle has come to, and the files that it [made] for the server, or somebody else did. */
  class Built(val result: MetadataResult, val made: Set<String>)

  fun compile(): Built = run("Building the plugin...", build::compile)

  /** Makes the plugin's jar as well. */
  fun pack(): Built = run("Packaging the plugin...", build::pack)

  private fun run(doing: String, task: () -> MetadataResult): Built {
    val first = ui.spin(doing, task)
    val meanwhile = recipe.built(first.metadataOrNull)
    if (meanwhile.savedMeanwhile.isEmpty()) return Built(first, meanwhile.forServer)
    val saved = shownPaths(build.projectDir, meanwhile.savedMeanwhile)
    ui.status("$saved changed meanwhile, so Gradle runs again")
    val second = ui.spin(doing, task)
    return Built(second, recipe.built(second.metadataOrNull).forServer)
  }
}
