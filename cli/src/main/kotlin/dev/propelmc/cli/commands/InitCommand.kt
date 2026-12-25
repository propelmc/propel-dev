package dev.propelmc.cli.commands

import com.github.ajalt.clikt.core.Context
import dev.propelmc.cli.Versions
import dev.propelmc.cli.config.PropelToml
import dev.propelmc.cli.config.ServerSource
import dev.propelmc.cli.gradle.ProjectFiles
import dev.propelmc.cli.propel.PropelApiException
import dev.propelmc.cli.propel.PropelEnvironment
import dev.propelmc.cli.ui.InteractivePrompts
import dev.propelmc.cli.ui.TerminalUI
import java.io.File

/**
 * `propel dev init`: writes a `propel.toml` for an existing Gradle project, whose build stays as it
 * is. Safe to run again.
 */
internal class InitCommand(
    ui: TerminalUI,
    private val prompts: InteractivePrompts,
    environment: PropelEnvironment,
    private val services: SetupServices,
) : PropelCommand("init", ui, environment) {
  private val eula by eulaOption()
  private val warm by warmOption()
  private val projectDir = File(System.getProperty("user.dir"))

  override fun help(context: Context) = "Write a propel.toml for an existing Gradle project"

  override fun act() {
    ui.header(Versions.propelDev())
    requirePlugin(projectDir)
    val hasRecipe = File(projectDir, PropelToml.FILE_NAME).exists()
    if (hasRecipe) checkRecipe()
    // Ask before the first file changes, so that cancelling leaves the project as it was. Where
    // nobody can answer, the file says no.
    val accepted = eula || (!hasRecipe && prompts.isInteractive && prompts.askForEula())
    val paper = if (hasRecipe) null else paperOfBuild()

    ui.block {
      if (paper == null) status("${PropelToml.FILE_NAME} already exists")
      else writeRecipe(paper, accepted)
      ignoreLocalState()
    }
    ui.block {
      success("Propel Dev is set up")
      if (!ProjectFiles.hasPlugin(projectDir)) {
        warning("There is no src/main/resources/plugin.yml yet. Without one, or a build that")
        status("makes one, there is no plugin to start")
      }
      if (!hasRecipe && !accepted) status(EULA_REMINDER)
      hint("Run 'propel dev' to start developing")
    }
    if (warm) services.warmUp.afterSetup(projectDir, accepted)
  }

  private fun checkRecipe() {
    if (readRecipe(projectDir) == null) {
      val problem = "${PropelToml.FILE_NAME} is not a file"
      throw CommandFailed(PropelApiException.RECIPE_INVALID, problem)
    }
  }

  private fun paperOfBuild(): ServerSource.Managed {
    val detected = StarterRecipe.versionOf(projectDir, metadata = null)
    if (detected == null) {
      ui.block {
        warning(
            "No Paper version found in the build, so propel.toml uses ${Versions.PAPER_UNNAMED}"
        )
      }
    }
    return services.forRecipe(ui, ServerSource.Managed(detected ?: Versions.PAPER_UNNAMED))
  }

  private fun TerminalUI.writeRecipe(paper: ServerSource.Managed, eula: Boolean) {
    File(projectDir, PropelToml.FILE_NAME).writeText(StarterRecipe.text(paper, eula))
    fileCreated("${PropelToml.FILE_NAME} (${StarterRecipe.recipe(paper, eula).server.type})")
  }

  private fun TerminalUI.ignoreLocalState() {
    val gitignore = File(projectDir, ".gitignore")
    val content = if (gitignore.isFile) gitignore.readText() else ""
    if (content.lines().any { it.trim().trim('/') == ".propel" }) return
    val separator = if (content.isEmpty() || content.endsWith("\n")) "" else "\n"
    val spacing = if (content.isEmpty()) "" else "\n"
    gitignore.appendText("$separator$spacing# Propel Dev\n.propel/\n")
    fileCreated("Added .propel/ to .gitignore")
  }
}
