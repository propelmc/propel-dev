package dev.propelmc.cli.commands

import dev.propelmc.cli.config.PropelToml
import dev.propelmc.cli.config.PropelTomlWriter
import dev.propelmc.cli.config.ServerSource
import dev.propelmc.cli.config.ServerSpec
import dev.propelmc.cli.propel.PropelApiException
import dev.propelmc.cli.ui.TerminalUI
import java.io.File
import java.io.IOException

/** Whom the commands ask that set a project up or keep it going. The tests have others. */
internal class SetupServices(
    val warmUp: WarmUp,
    /**
     * The newest build of a software and a version of it. Throws an [IOException] that says why
     * not.
     */
    val newestBuild: (String, String) -> Long = PaperBuilds()::newest,
) {
  /**
   * [paper] with the number of its newest build, for a `propel.toml` with which everybody gets the
   * same server. Without it, and a word on that, where nobody can say. A version that PaperMC does
   * not have ends the command, before anything is written.
   */
  fun forRecipe(ui: TerminalUI, paper: ServerSource.Managed): ServerSource.Managed =
      try {
        withBuild(ui, paper)
      } catch (e: NoPaperException) {
        val wayOut = e.wayOut ?: throw e.ends()
        ui.block {
          warning("${e.message}")
          status(wayOut)
        }
        paper
      } catch (e: IOException) {
        ui.block {
          warning("${PropelToml.FILE_NAME} names no build of Paper: ${e.message}")
          status("'propel dev warm --refresh' adds it, so that everybody gets the same server")
        }
        paper
      }

  /**
   * [paper] with its newest build, or the one it has. Throws an [IOException] that says why not.
   */
  fun withBuild(ui: TerminalUI, paper: ServerSource.Managed): ServerSource.Managed =
      if (paper.build != null) paper
      else paper.copy(build = askForNewest(ui, ServerSpec.PAPER, paper.version))

  private fun askForNewest(ui: TerminalUI, software: String, version: String): Long =
      ui.spin("Asking for the newest build...") { newestBuild(software, version) }

  /**
   * `--refresh`: [recipe] with the newest build of its server, which the project's `propel.toml`
   * then names.
   */
  fun refreshed(ui: TerminalUI, projectDir: File, recipe: PropelToml): PropelToml {
    val server = recipe.server
    val source = server.source as? ServerSource.Managed ?: return recipe
    if (server.software !in PaperBuilds.SOFTWARE) {
      if (source.build != null) {
        ui.block { warning("${server.type} stays: only Paper's and Folia's newest build is known") }
      }
      return recipe
    }
    val newest = newestFor(ui, server, source.version)
    // Whoever names a newer one has one that is not stable yet.
    if (source.build != null && source.build >= newest) return recipe
    val moved = recipe.copy(server = server.copy(source = source.copy(build = newest)))
    val file = File(projectDir, PropelToml.FILE_NAME)
    val text =
        PropelTomlWriter.withBuild(file.readText(), newest)
            ?: throw CommandFailed(
                PropelApiException.RECIPE_INVALID,
                "${file.name} has its server in a way that this cannot change",
                listOf("Write type = \"${moved.server.type}\" there"),
            )
    file.writeText(text)
    ui.block { success("${file.name} names ${moved.server.type} now, no longer ${server.type}") }
    return moved
  }

  private fun newestFor(ui: TerminalUI, server: ServerSpec, version: String): Long =
      try {
        askForNewest(ui, server.software, version)
      } catch (e: NoPaperException) {
        throw e.ends()
      } catch (e: IOException) {
        val problem = "The newest build of ${server.type} is not known: ${e.message}"
        throw CommandFailed(PropelApiException.DOWNLOAD_FAILED, problem).because(e)
      }

  private fun NoPaperException.ends() =
      CommandFailed(PropelApiException.NOT_FOUND, message.orEmpty(), listOfNotNull(wayOut))
          .because(this)
}
