package dev.propelmc.cli.commands

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.ProgramResult
import dev.propelmc.cli.Versions
import dev.propelmc.cli.config.PropelToml
import dev.propelmc.cli.config.PropelTomlException
import dev.propelmc.cli.config.PropelTomlReader
import dev.propelmc.cli.config.ServerSource
import dev.propelmc.cli.gradle.ProjectFiles
import dev.propelmc.cli.ui.EXIT_CANCELLED
import dev.propelmc.cli.ui.InteractivePrompts
import dev.propelmc.cli.ui.PromptCancelledException
import dev.propelmc.cli.ui.TerminalUI
import java.io.File

/**
 * `propel dev init`: writes a `propel.toml` for an existing Gradle project, whose build stays as it
 * is. Safe to run again.
 */
internal class InitCommand(
    private val ui: TerminalUI,
    private val prompts: InteractivePrompts,
    private val services: SetupServices = SetupServices(WarmUp(ui)),
) : CliktCommand(name = "init") {
  private val eula by eulaOption()
  private val warm by warmOption()
  private val projectDir = File(System.getProperty("user.dir"))

  override fun help(context: Context) = "Write a propel.toml for an existing Gradle project"

  override fun run() {
    try {
      ui.header(Versions.propelDev())
      init()
    } catch (_: PromptCancelledException) {
      ui.cancelled()
      throw ProgramResult(EXIT_CANCELLED)
    } finally {
      ui.endView()
    }
  }

  private fun init() {
    if (!ProjectFiles.isGradleProject(projectDir)) {
      ui.fail("There is no Gradle project in this directory", ProjectFiles.wayOut(projectDir))
    }
    if (ProjectFiles.isAbovePlugins(projectDir)) {
      ui.fail("There is no plugin in this project", ProjectFiles.wayOut(projectDir))
    }
    // Ask before the first file changes, so that cancelling leaves the project as it was.
    val hasRecipe = File(projectDir, PropelToml.FILE_NAME).exists()
    val accepted = eula || (!hasRecipe && prompts.askForEula())

    val paper = if (hasRecipe) null else paperOfBuild()

    var complete = true
    ui.block {
      complete = if (paper == null) checkRecipe() else writeRecipe(paper, accepted)
      ignoreLocalState()
    }
    ui.block {
      if (!complete) throw ProgramResult(1)
      success("Propel Dev is set up")
      if (!ProjectFiles.hasPlugin(projectDir)) {
        warning("There is no src/main/resources/plugin.yml yet. Without one, or a build that")
        status("makes one, there is no plugin to start")
      }
      if (!hasRecipe && !accepted) eulaReminder()
      status("Run 'propel dev' to start developing")
    }
    if (warm) services.warmUp.afterSetup(projectDir, accepted)
  }

  private fun TerminalUI.checkRecipe(): Boolean =
      try {
        val isThere = PropelTomlReader.readProject(projectDir) != null
        if (isThere) status("${PropelToml.FILE_NAME} already exists")
        else error("${PropelToml.FILE_NAME} is not a file")
        isThere
      } catch (e: PropelTomlException) {
        error("${PropelToml.FILE_NAME} already exists, but Propel would refuse it:")
        e.problems.forEach { status(it) }
        false
      }

  private fun paperOfBuild(): ServerSource.Managed {
    val detected = StarterRecipe.versionOf(projectDir, metadata = null)
    if (detected == null) {
      ui.block {
        warning(
            "No Paper version found in the build, so propel.toml uses ${Versions.PAPER_DEFAULT}"
        )
      }
    }
    return services.forRecipe(ui, ServerSource.Managed(detected ?: Versions.PAPER_DEFAULT))
  }

  private fun TerminalUI.writeRecipe(paper: ServerSource.Managed, eula: Boolean): Boolean {
    File(projectDir, PropelToml.FILE_NAME).writeText(StarterRecipe.text(paper, eula))
    fileCreated("${PropelToml.FILE_NAME} (${StarterRecipe.recipe(paper, eula).server.type})")
    return true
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
