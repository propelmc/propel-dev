package dev.propelmc.cli.commands

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import dev.propelmc.cli.Versions
import dev.propelmc.cli.config.PropelToml
import dev.propelmc.cli.gradle.GradleBridge
import dev.propelmc.cli.gradle.ProjectFiles
import dev.propelmc.cli.ui.TerminalUI
import java.io.File

/**
 * `propel dev warm`: has the server made that projects share, so that the next `propel dev` need
 * not wait for Paper to start. For the project here, or for one that `propel dev new` is yet to
 * make. Asks nothing, so it can run unattended, and changes nothing in the project.
 */
internal class WarmCommand(
    private val ui: TerminalUI,
    private val warmUp: WarmUp,
) : CliktCommand(name = "warm") {
  private val paper by
      paperOption("Minecraft version of the server that 'propel dev new' would give a project")
  private val eula by eulaOption()
  private val refresh by option("--refresh", help = "Look for a newer build of Paper, too").flag()
  private val projectDir = File(System.getProperty("user.dir"))

  override fun help(context: Context) = "Prepare the base server ahead of the first start"

  override fun run() {
    try {
      ui.header(Versions.propelDev())
      warm()
    } finally {
      ui.endView()
    }
  }

  private fun warm() {
    // With a version it is about a project that is yet to come, and nothing here has a say.
    val ofProject = if (paper == null) ui.readRecipe(projectDir) else null
    val recipe = ofProject ?: StarterRecipe.recipe(paper ?: versionHere(), eula = false)
    ui.block { info("Server:", recipe.server.type) }
    val problem =
        warmUp.run(
            projectDir,
            if (eula) recipe.withEula() else recipe,
            hasLock = paper == null,
            refresh,
        ) ?: return
    val hint =
        when {
          problem.cause != WarmUp.Cause.EULA -> null
          ofProject == null -> "To accept it, add --eula ($EULA_URL)"
          else ->
              "To accept it, add --eula, or set eula = true in ${PropelToml.FILE_NAME} ($EULA_URL)"
        }
    ui.fail(
        "The base server was not warmed: ${problem.message}",
        problem.details + listOfNotNull(hint),
    )
  }

  /** As `propel dev` picks it where there is no recipe, but without a build of its own. */
  private fun versionHere(): String {
    val metadata = GradleBridge(projectDir, ui).lastMetadata()
    StarterRecipe.versionOf(projectDir, metadata)?.let {
      return it
    }
    if (ProjectFiles.isGradleProject(projectDir)) {
      ui.block {
        warning("No Paper version found in the build, so this is for ${Versions.PAPER_DEFAULT}")
        status("Build the project first, or name another one with --paper")
      }
    }
    return Versions.PAPER_DEFAULT
  }
}
