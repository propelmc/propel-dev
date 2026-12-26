package dev.propelmc.cli.commands

import dev.propelmc.cli.config.PropelToml
import dev.propelmc.cli.config.PropelTomlException
import dev.propelmc.cli.config.PropelTomlReader
import dev.propelmc.cli.config.SnapshotTuning
import dev.propelmc.cli.propel.PropelApiException
import dev.propelmc.cli.propel.PropelClient
import dev.propelmc.cli.propel.PropelEnvironment
import dev.propelmc.cli.server.DevCache
import dev.propelmc.cli.server.EmbeddedJars
import dev.propelmc.cli.server.LayerZeroWarmer
import dev.propelmc.cli.server.LocalInputException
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
    private val propel: ((String) -> Unit) -> PropelClient,
    private val environment: PropelEnvironment,
    private val embedded: () -> EmbeddedJars = EmbeddedJars::load,
    private val cache: () -> DevCache = DevCache::ofThisUser,
    private val tuning: () -> SnapshotTuning = SnapshotTuning::ofThisUser,
) {
  /**
   * For [recipe]. [hasLock]: whether the project's `propel.lock` says what it pins of that.
   * [refresh]: whether to ask Propel for the server even if it is there, and so for a newer build
   * of Paper. Says what it came to, or throws a [CommandFailed].
   */
  fun run(projectDir: File, recipe: PropelToml, hasLock: Boolean, refresh: Boolean) = orFailed {
    make(projectDir, recipe, hasLock, refresh)
  }

  /**
   * The same for the project that a command has just set up, which is done whatever comes of this,
   * so what goes wrong is only told. [isAccepted]: whether the user has accepted the EULA in that
   * command. Otherwise the recipe has to say so.
   */
  fun afterSetup(projectDir: File, isAccepted: Boolean) {
    try {
      orFailed {
        val recipe = checkNotNull(PropelTomlReader.readProject(projectDir)) { "it was set up" }
        make(projectDir, if (isAccepted) recipe.withEula() else recipe)
      }
    } catch (e: CommandFailed) {
      ui.block {
        warning("No snapshot was made: ${e.message}")
        (e.lines + e.hints).forEach(::status)
        // With what is wrong in the recipe, it would come to the same.
        if (e.code != PropelApiException.RECIPE_INVALID) {
          status("The first 'propel dev' takes longer without it. 'propel dev warm' tries again")
        }
      }
    }
  }

  private fun make(
      projectDir: File,
      recipe: PropelToml,
      hasLock: Boolean = true,
      refresh: Boolean = false,
  ) {
    if (!Switches.wantsLayers(environment)) throw WarmRefusedException(Switches.NOT_LAYERED)
    val known = cache()
    val warmer =
        LayerZeroWarmer(
            projectDir.toPath(),
            embedded(),
            if (refresh) known.withoutSnapshots() else known,
            tuning(),
        )
    val lock = if (hasLock) ProjectServers.lockOf(projectDir.toPath()) else null
    // Before Propel is woken, as there may be nothing to ask it for.
    val order = warmer.order(recipe, lock)
    val began = System.currentTimeMillis()
    val result = warm(warmer, order)
    ui.block {
      if (result.alreadyWarm) success("The snapshot is there already")
      else success("Snapshot ready", formatDurationMs(System.currentTimeMillis() - began))
      result.snapshot.joinWarning?.let(::joinWarning)
      if (warmer.mayDownload(recipe, lock)) {
        status("If a plugin downloads what it needs, 'propel dev' makes another snapshot for that")
      }
    }
  }

  private fun orFailed(work: () -> Unit) =
      try {
        work()
      } catch (e: WarmRefusedException) {
        throw if (e.isAboutEula) eulaNotAccepted() else ofRecipe(e)
      } catch (e: PropelTomlException) {
        throw refused(e)
      } catch (e: LocalInputException) {
        throw ofRecipe(e)
      } catch (e: IOException) {
        e.rethrowInterrupt()
        throw commandFailed(e, ui.verbose)
      }

  private fun ofRecipe(e: Exception) =
      CommandFailed(PropelApiException.RECIPE_INVALID, e.message.orEmpty())

  private fun warm(warmer: LayerZeroWarmer, order: SnapshotOrder): WarmResult =
      ui.spin("Making the snapshot...") {
        propel(ui::spinSubstatus).use { client ->
          warmer.warm(client, order) { progress ->
            progress.msg?.let { ui.spinSubstatus("${progress.phase}: $it") }
          }
        }
      }
}

/** This recipe, after the user has said on the command line that they accept the EULA. */
internal fun PropelToml.withEula(): PropelToml = copy(server = server.copy(eula = true))
