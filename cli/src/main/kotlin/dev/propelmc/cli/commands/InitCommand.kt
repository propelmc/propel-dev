package dev.propelmc.cli.commands

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.ProgramResult
import dev.propelmc.cli.Versions
import dev.propelmc.cli.config.PropelToml
import dev.propelmc.cli.config.PropelTomlException
import dev.propelmc.cli.config.PropelTomlReader
import dev.propelmc.cli.ui.EXIT_CANCELLED
import dev.propelmc.cli.ui.InteractivePrompts
import dev.propelmc.cli.ui.PromptCancelledException
import dev.propelmc.cli.ui.TerminalUI
import java.io.File

/** `propel dev init`: adds Propel Dev to an existing Gradle project. Safe to run again. */
internal class InitCommand(
    private val ui: TerminalUI,
    private val prompts: InteractivePrompts,
    private val warmUp: WarmUp = WarmUp(ui),
) : CliktCommand(name = "init") {
  private val eula by eulaOption()
  private val warm by warmOption()
  private val projectDir = File(System.getProperty("user.dir"))

  override fun help(context: Context) = "Add Propel Dev to an existing Gradle project"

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
    val buildFile = buildFileIn(projectDir)
    if (buildFile == null) {
      ui.block { error("No build.gradle.kts or build.gradle in this directory") }
      throw ProgramResult(1)
    }
    // Ask before the first file changes, so that cancelling leaves the project as it was.
    val hasRecipe = File(projectDir, PropelToml.FILE_NAME).exists()
    val accepted = eula || (!hasRecipe && prompts.askForEula())

    var complete = true
    ui.block {
      status("Found ${buildFile.name}")
      complete = applyPlugin(buildFile) && complete
      complete = resolveFromMavenLocal() && complete
      complete = (if (hasRecipe) checkRecipe() else writeRecipe(accepted)) && complete
      ignoreLocalState()
    }
    ui.block {
      if (!complete) {
        warning("Almost there: finish the steps marked above")
        throw ProgramResult(1)
      }
      success("Propel Dev is set up")
      if (!hasRecipe && !accepted) eulaReminder()
      status("Run 'propel dev' to start developing")
    }
    if (warm) warmUp.afterSetup(projectDir, accepted)
  }

  /** Each step answers false when it left something for the user to do. */
  private fun TerminalUI.applyPlugin(buildFile: File): Boolean {
    val content = buildFile.readText()
    if (PLUGIN_ID in content) {
      status("Gradle plugin already applied")
      return true
    }
    val version = Versions.propelDev()
    val line =
        if (buildFile.name.endsWith(".kts")) "id(\"$PLUGIN_ID\") version \"$version\""
        else "id '$PLUGIN_ID' version '$version'"
    val block = PLUGINS_BLOCK.find(content)
    val updated =
        when {
          block != null -> {
            val restOfLine = content.substring(block.range.last + 1).substringBefore('\n')
            val suffix = if (restOfLine.isNotBlank()) "\n" else ""
            content.replaceRange(block.range, "${block.value}\n    $line$suffix")
          }
          // Only a buildscript block may come before plugins { }, and it is not ours to parse.
          BUILDSCRIPT_BLOCK.containsMatchIn(content) -> null
          else -> "plugins {\n    $line\n}\n\n$content"
        }
    if (updated == null) {
      warning("Add this to a plugins { } block in ${buildFile.name}: $line")
      return false
    }
    buildFile.writeText(updated)
    fileCreated("Added the Gradle plugin to ${buildFile.name}")
    return true
  }

  /** Only for a Gradle plugin that was published to this machine, and so is nowhere else. */
  private fun TerminalUI.resolveFromMavenLocal(): Boolean {
    if (!ProjectTemplates.gradlePluginInMavenLocal()) return true
    val settings =
        listOf("settings.gradle.kts", "settings.gradle")
            .map { File(projectDir, it) }
            .find { it.isFile } ?: File(projectDir, "settings.gradle.kts")
    val content = if (settings.isFile) settings.readText() else ""
    if ("mavenLocal()" in content) return true
    if ("pluginManagement" in content) {
      warning("Add mavenLocal() to the pluginManagement repositories in ${settings.name}")
      return false
    }
    settings.writeText(ProjectTemplates.PLUGIN_MANAGEMENT_BLOCK + content)
    fileCreated("Added mavenLocal() to ${settings.name}")
    return true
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

  private fun TerminalUI.writeRecipe(eula: Boolean): Boolean {
    val detected = StarterRecipe.versionOf(projectDir, metadata = null)
    if (detected == null) {
      warning("No Paper version found in the build, so propel.toml uses ${Versions.PAPER_DEFAULT}")
    }
    val version = detected ?: Versions.PAPER_DEFAULT
    File(projectDir, PropelToml.FILE_NAME).writeText(StarterRecipe.text(version, eula))
    fileCreated("${PropelToml.FILE_NAME} (Paper $version)")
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

  private companion object {
    const val PLUGIN_ID = "dev.propelmc"
    val PLUGINS_BLOCK = Regex("""^plugins\s*\{""", RegexOption.MULTILINE)
    val BUILDSCRIPT_BLOCK = Regex("""^buildscript\s*\{""", RegexOption.MULTILINE)
  }
}

/** The script of the Gradle project in [directory], or null when there is none. */
internal fun buildFileIn(directory: File): File? =
    listOf("build.gradle.kts", "build.gradle").map { File(directory, it) }.find { it.isFile }
