package dev.propelmc.cli.session

import dev.propelmc.cli.Versions
import dev.propelmc.cli.config.PluginStarts
import dev.propelmc.cli.gradle.ProjectMetadata
import dev.propelmc.cli.ui.TerminalUI

/**
 * What a build that worked says about the server to come, and nobody would guess from an error
 * there. Each is said once, for as long as it stays so.
 */
internal class BuildNotices(private val ui: TerminalUI, private val recipe: ProjectRecipe) {
  private class Notice(val what: String, vararg val hints: String)

  private var said = emptySet<String>()

  fun about(build: ProjectMetadata) {
    val now = listOfNotNull(guess(build), missing(build), otherNames(build), otherDev())
    for (notice in now.filter { it.what !in said }) {
      ui.warning(notice.what)
      notice.hints.forEach(ui::status)
    }
    said = now.map { it.what }.toSet()
  }

  private fun guess(build: ProjectMetadata) =
      if (!recipe.isGuess(build)) null
      else
          Notice(
              "Nothing says which Paper this is for, so the server is ${Versions.PAPER_UNNAMED}",
              "For another one: 'propel dev init', and then type = \"paper@${Versions.PAPER_DEFAULT}\" " +
                  "under [server] in propel.toml",
              "A newer Paper converts the dev world for good",
          )

  private fun missing(build: ProjectMetadata) =
      build.missingLibraries
          .ifEmpty { null }
          ?.let { Notice("Gradle did not find ${it.joinToString()}. The server goes without") }

  private fun otherNames(build: ProjectMetadata): Notice? {
    val server = recipe.effective(build).server
    if (!build.hasReobfJar || PluginStarts.hasMojangNames(server)) return null
    return Notice(
        "Code that uses Minecraft's own classes (net.minecraft) does not work on ${server.type}",
        "Propel Dev loads your classes with Mojang's names, which Paper only has since 1.20.5",
    )
  }

  /** Players are at the port that there is, and what is kept is of the one mode. */
  private fun otherDev() =
      if (!recipe.hasOtherDev) null
      else
          Notice(
              "The port or the mode under [dev] in propel.toml has changed. That counts from the " +
                  "next 'propel dev' on"
          )
}
