package dev.propelmc.cli.commands

import dev.propelmc.cli.config.PropelToml
import dev.propelmc.cli.config.PropelTomlException
import dev.propelmc.cli.config.PropelTomlReader
import dev.propelmc.cli.config.SnapshotTuning
import dev.propelmc.cli.propel.PropelApiException
import dev.propelmc.cli.propel.PropelClient
import dev.propelmc.cli.propel.PropelConnection
import dev.propelmc.cli.propel.PropelUnreachableException
import dev.propelmc.cli.server.DevCache
import dev.propelmc.cli.server.EmbeddedJars
import dev.propelmc.cli.server.LayerZeroWarmer
import dev.propelmc.cli.server.ProjectServers
import dev.propelmc.cli.server.SnapshotOrder
import dev.propelmc.cli.server.WarmRefusedException
import dev.propelmc.cli.server.WarmResult
import dev.propelmc.cli.ui.TerminalUI
import dev.propelmc.cli.util.formatDurationMs
import dev.propelmc.cli.util.rethrowInterrupt
import java.io.File
import java.io.IOException

/**
 * Has the server made that projects share, ahead of the first `propel dev`, and shows how that
 * goes: the work of `propel dev warm`, and of `--warm` where a project is set up. Nothing is opened
 * or read before somebody asks for it. The tests have another Propel.
 */
internal class WarmUp(
    private val ui: TerminalUI,
    /** Finds the daemon and wakes it. The argument hears what Propel says meanwhile. */
    private val propel: ((String) -> Unit) -> PropelClient = { PropelConnection().open(it) },
    private val embedded: () -> EmbeddedJars = EmbeddedJars::load,
    private val cache: () -> DevCache = DevCache::ofThisUser,
    private val tuning: () -> SnapshotTuning = SnapshotTuning::ofThisMachine,
    private val environment: Map<String, String> = System.getenv(),
) {
  /** Why there is no server. Both texts are for the user. */
  class Problem(
      val message: String,
      val details: List<String> = emptyList(),
      /** Whether the recipe has to be another one first. */
      val isOfRecipe: Boolean = false,
  )

  /**
   * For [recipe], with what the [lock] pins of it. [refresh]: whether to ask Propel for it even if
   * it is there, and so for a newer build of Paper. Says what it came to, unless there is a
   * [Problem]. That is the caller's to tell.
   */
  fun run(
      projectDir: File,
      recipe: PropelToml,
      lock: String?,
      refresh: Boolean = false,
  ): Problem? =
      try {
        val known = cache()
        val warmer =
            LayerZeroWarmer(
                projectDir.toPath(),
                embedded(),
                if (refresh || DevCommand.asksForNewBase(environment)) known.withoutSnapshots()
                else known,
                tuning(),
            )
        val result = warm(warmer, warmer.order(recipe, lock))
        ui.block {
          if (result.alreadyWarm) success("Base server already warm")
          else success("Base server ready", formatDurationMs(result.durationMs))
        }
        null
      } catch (e: WarmRefusedException) {
        val hint = EULA_HINT.takeIf { e.isAboutEula }
        Problem(e.message.orEmpty(), listOfNotNull(hint), isOfRecipe = !e.isAboutEula)
      } catch (e: PropelTomlException) {
        Problem(e.headline, e.problems)
      } catch (e: IOException) {
        e.rethrowInterrupt()
        Problem(e.message ?: e.javaClass.simpleName, detailsOf(e))
      }

  private fun warm(warmer: LayerZeroWarmer, order: SnapshotOrder): WarmResult =
      ui.spin("Warming the base server...") {
        propel(ui::spinSubstatus).use { client ->
          warmer.warm(client, order) { progress ->
            progress.msg?.let { ui.spinSubstatus("${progress.phase}: $it") }
          }
        }
      }

  private fun detailsOf(e: IOException): List<String> =
      when (e) {
        is PropelApiException -> e.logTail + e.problems
        is PropelUnreachableException -> listOf("'propel doctor' says what is wrong")
        else -> emptyList()
      }

  /**
   * For the project that a command has just set up, which is done whatever comes of this. Only with
   * an accepted EULA: by its recipe, or by the command's `--eula`, which [isAccepted] tells.
   */
  fun afterSetup(projectDir: File, isAccepted: Boolean) {
    val problem =
        try {
          val recipe = checkNotNull(PropelTomlReader.readProject(projectDir)) { "no recipe" }
          val accepted = if (isAccepted) recipe.withEula() else recipe
          if (accepted.server.eula == true) {
            run(projectDir, accepted, ProjectServers.lockOf(projectDir.toPath()))
          } else Problem("that takes an accepted Minecraft EULA")
        } catch (e: PropelTomlException) {
          Problem(e.headline, e.problems)
        } ?: return
    ui.block {
      warning("The base server was not warmed: ${problem.message}")
      problem.details.forEach { status(it) }
      if (!problem.isOfRecipe) {
        status("The first 'propel dev' takes longer without it. 'propel dev warm' tries again")
      }
    }
  }

  private companion object {
    const val EULA_HINT = "To accept it, add --eula, or set eula = true in propel.toml ($EULA_URL)"
  }
}

/** This recipe, after the user has said on the command line that they accept the EULA. */
internal fun PropelToml.withEula(): PropelToml = copy(server = server.copy(eula = true))
