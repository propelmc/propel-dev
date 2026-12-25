package dev.propelmc.cli.commands

import dev.propelmc.cli.config.PropelToml
import dev.propelmc.cli.config.ServerSource
import dev.propelmc.cli.config.ServerSpec
import dev.propelmc.cli.ui.TerminalUI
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
        val wayOut = e.wayOut ?: ui.fail("${e.message}")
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

  fun askForNewest(ui: TerminalUI, software: String, version: String): Long =
      ui.spin("Asking for the newest build...") { newestBuild(software, version) }
}
