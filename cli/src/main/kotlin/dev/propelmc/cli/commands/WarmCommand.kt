package dev.propelmc.cli.commands

import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import dev.propelmc.cli.Versions
import dev.propelmc.cli.config.ServerSource
import dev.propelmc.cli.gradle.GradleBridge
import dev.propelmc.cli.gradle.ProjectFiles
import dev.propelmc.cli.propel.PropelEnvironment
import dev.propelmc.cli.ui.TerminalUI
import java.io.File
import java.io.IOException

/**
 * `propel dev warm`: has the server made that projects share, so that the next `propel dev` need
 * not wait for Paper to start. For the project here, or for one that `propel dev new` is yet to
 * make. Asks nothing, so it can run unattended. With `--refresh` it moves the project's
 * `propel.toml` to the newest build of Paper, and changes nothing else in the project.
 */
internal class WarmCommand(
    ui: TerminalUI,
    environment: PropelEnvironment,
    private val services: SetupServices,
) : PropelCommand("warm", ui, environment) {
  private val paper by
      paperOption("Minecraft version of the server that 'propel dev new' would give a project")
  private val eula by eulaOption()
  private val refresh by
      option(
              "--refresh",
              help =
                  "Take Paper's newest build into propel.toml, get published plugins again whose " +
                      "file was replaced, and retry a test player who could not join",
          )
          .flag()
  private val projectDir = File(System.getProperty("user.dir"))

  override fun help(context: Context) = "Make the snapshot ahead of the first start"

  override fun act() {
    ui.header(Versions.propelDev())
    // With a version it is about a project that is yet to come, and nothing here has a say.
    val asked = paper?.let(::ofNewProject)
    val ofProject =
        if (asked == null)
            readRecipe(projectDir)?.let {
              if (refresh) services.refreshed(ui, projectDir, it) else it
            }
        else null
    val recipe =
        ofProject
            ?: StarterRecipe.recipe(asked ?: ServerSource.Managed(versionHere()), eula = false)
    if (!ui.quiet) ui.block { info("Server:", recipe.server.type) }
    services.warmUp.run(
        projectDir,
        if (eula) recipe.withEula() else recipe,
        hasLock = paper == null,
        refresh,
    )
  }

  /** What `propel dev new` writes for [paper], which is without a build where nobody can say. */
  private fun ofNewProject(paper: ServerSource.Managed): ServerSource.Managed =
      try {
        services.withBuild(ui, paper)
      } catch (_: IOException) {
        paper
      }

  /** As `propel dev` picks it where there is no recipe, but without a build of its own. */
  private fun versionHere(): String {
    val metadata = GradleBridge(projectDir, ui).lastMetadata()
    StarterRecipe.versionOf(projectDir, metadata)?.let {
      return it
    }
    if (ProjectFiles.isGradleProject(projectDir)) {
      ui.block {
        warning("No Paper version found in the build, so this is for ${Versions.PAPER_UNNAMED}")
        status("Build the project first, or name another one with --paper")
      }
      return Versions.PAPER_UNNAMED
    }
    return Versions.PAPER_DEFAULT
  }
}
