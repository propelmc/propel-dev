package dev.propelmc.cli.commands

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import dev.propelmc.cli.Versions
import dev.propelmc.cli.config.PropelToml
import dev.propelmc.cli.config.PropelTomlException
import dev.propelmc.cli.config.PropelTomlReader
import dev.propelmc.cli.gradle.PaperVersionDetector
import dev.propelmc.cli.server.ProjectServers
import dev.propelmc.cli.ui.TerminalUI
import java.io.File

/**
 * `propel dev warm`: has the server made that projects share, so that the next `propel dev` need
 * not wait for Paper to start. For the project here, or for one that `propel create` is yet to
 * make. Asks nothing, so it can run unattended, and changes nothing in the project.
 */
internal class WarmCommand(
    private val ui: TerminalUI,
    private val warmUp: WarmUp,
) : CliktCommand(name = "warm") {
  private val paper by
      paperOption("Minecraft version of the server that 'propel create' would give a project")
  private val eula by option("--eula", help = "Accept the Minecraft EULA ($EULA_URL)").flag()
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
    val declared = if (paper == null) readRecipe() else null
    val recipe = declared ?: StarterRecipe.recipe(paper ?: detected(), eula = false)
    val lock = if (paper == null) ProjectServers.lockOf(projectDir.toPath()) else null
    ui.block { info("Server:", recipe.server.type) }
    val problem =
        warmUp.run(projectDir, if (eula) recipe.withEula() else recipe, lock, refresh) ?: return
    fail("The base server was not warmed: ${problem.message}", problem.details)
  }

  /** As `propel dev` picks it where there is no recipe, as far as that takes no build. */
  private fun detected() = PaperVersionDetector.detect(projectDir) ?: Versions.PAPER_DEFAULT

  private fun readRecipe(): PropelToml? =
      try {
        PropelTomlReader.readProject(projectDir)
      } catch (e: PropelTomlException) {
        fail(e.headline, e.problems)
      }

  private fun fail(message: String, details: List<String>): Nothing {
    ui.block {
      error(message)
      details.forEach { status(it) }
    }
    throw ProgramResult(1)
  }
}
