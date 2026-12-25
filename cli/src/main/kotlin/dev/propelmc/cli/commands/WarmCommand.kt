package dev.propelmc.cli.commands

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import dev.propelmc.cli.Versions
import dev.propelmc.cli.config.PropelToml
import dev.propelmc.cli.config.PropelTomlWriter
import dev.propelmc.cli.config.ServerSource
import dev.propelmc.cli.gradle.GradleBridge
import dev.propelmc.cli.gradle.ProjectFiles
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
    private val ui: TerminalUI,
    private val services: SetupServices,
) : CliktCommand(name = "warm") {
  private val paper by
      paperOption("Minecraft version of the server that 'propel dev new' would give a project")
  private val eula by eulaOption()
  private val refresh by
      option("--refresh", help = "Have propel.toml name Paper's newest build first").flag()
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
    val asked = paper?.let(::ofNewProject)
    val ofProject =
        if (asked == null) ui.readRecipe(projectDir)?.let { if (refresh) refreshed(it) else it }
        else null
    val recipe =
        ofProject
            ?: StarterRecipe.recipe(asked ?: ServerSource.Managed(versionHere()), eula = false)
    ui.block { info("Server:", recipe.server.type) }
    val problem =
        services.warmUp.run(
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

  /** What `propel dev new` writes for [paper], which is without a build where nobody can say. */
  private fun ofNewProject(paper: ServerSource.Managed): ServerSource.Managed =
      try {
        services.withBuild(ui, paper)
      } catch (_: IOException) {
        paper
      }

  /** [recipe] with the newest build of its server, which `propel.toml` then names. */
  private fun refreshed(recipe: PropelToml): PropelToml {
    val server = recipe.server
    val source = server.source as? ServerSource.Managed ?: return recipe
    if (server.software !in PaperBuilds.SOFTWARE) {
      if (source.build != null) {
        ui.block { warning("${server.type} stays: only Paper's and Folia's newest build is known") }
      }
      return recipe
    }
    val newest =
        try {
          services.askForNewest(ui, server.software, source.version)
        } catch (e: IOException) {
          ui.fail("The newest build of ${server.type} is not known: ${e.message}")
        }
    // Whoever names a newer one has one that is not stable yet.
    if (source.build != null && source.build >= newest) return recipe
    val moved = recipe.copy(server = server.copy(source = source.copy(build = newest)))
    val file = File(projectDir, PropelToml.FILE_NAME)
    val text = PropelTomlWriter.withBuild(file.readText(), newest)
    if (text == null) {
      ui.fail(
          "${file.name} has its server in a way that this cannot change",
          listOf("Write type = \"${moved.server.type}\" there"),
      )
    }
    file.writeText(text)
    ui.block { success("${file.name} names ${moved.server.type} now, no longer ${server.type}") }
    return moved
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
