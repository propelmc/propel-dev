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
    private val propel: ((String) -> Unit) -> PropelClient = { PropelConnection().open(it) },
    private val embedded: () -> EmbeddedJars = EmbeddedJars::load,
    private val cache: () -> DevCache = DevCache::ofThisUser,
    private val tuning: () -> SnapshotTuning = SnapshotTuning::ofThisMachine,
    private val environment: Map<String, String> = System.getenv(),
) {
  /** What has to change before there can be a server. */
  enum class Cause {
    /** Nobody has accepted the Minecraft EULA. */
    EULA,

    /** The recipe, a file that it goes by, or a setting in the environment. */
    PROJECT,

    /** Nothing here: the next time, it may work. */
    PROPEL,
  }

  /** Why there is no server. Both texts are for the user. */
  class Problem(val message: String, val cause: Cause, val details: List<String> = emptyList())

  /**
   * For [recipe]. [hasLock]: whether the project's `propel.lock` says what it pins of that.
   * [refresh]: whether to ask Propel for the server even if it is there, and so for a newer build
   * of Paper. Says what it came to, unless there is a [Problem]. That is the caller's to tell.
   */
  fun run(
      projectDir: File,
      recipe: PropelToml,
      hasLock: Boolean,
      refresh: Boolean,
  ): Problem? = problemOf { make(projectDir, recipe, hasLock, refresh) }

  /**
   * The same for the project that a command has just set up, which is done whatever comes of this,
   * so a [Problem] is told here. [isAccepted]: whether the user has accepted the EULA in that
   * command. Otherwise the recipe has to say so.
   */
  fun afterSetup(projectDir: File, isAccepted: Boolean) {
    val problem =
        problemOf {
          val recipe = checkNotNull(PropelTomlReader.readProject(projectDir)) { "it was set up" }
          make(projectDir, if (isAccepted) recipe.withEula() else recipe)
        } ?: return
    ui.block {
      warning("The base server was not warmed: ${problem.message}")
      problem.details.forEach { status(it) }
      when (problem.cause) {
        Cause.EULA -> status("Once propel.toml says eula = true, 'propel dev warm' makes up for it")
        Cause.PROPEL ->
            status("The first 'propel dev' takes longer without it. 'propel dev warm' tries again")
        Cause.PROJECT -> {} // Neither would help.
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
    val asksAnyway = refresh || Switches.wantsNewBase(environment)
    val warmer =
        LayerZeroWarmer(
            projectDir.toPath(),
            embedded(),
            if (asksAnyway) known.withoutSnapshots() else known,
            tuning(),
        )
    val lock = if (hasLock) ProjectServers.lockOf(projectDir.toPath()) else null
    // Before Propel is woken, as there may be nothing to ask it for.
    val order = warmer.order(recipe, lock)
    val began = System.currentTimeMillis()
    val result = warm(warmer, order)
    ui.block {
      if (result.alreadyWarm) success("Base server already warm")
      else success("Base server ready", formatDurationMs(System.currentTimeMillis() - began))
    }
  }

  private fun problemOf(work: () -> Unit): Problem? =
      try {
        work()
        null
      } catch (e: WarmRefusedException) {
        Problem(e.message.orEmpty(), if (e.isAboutEula) Cause.EULA else Cause.PROJECT)
      } catch (e: PropelTomlException) {
        Problem(e.headline, Cause.PROJECT, e.problems)
      } catch (e: LocalInputException) {
        Problem(e.message.orEmpty(), Cause.PROJECT)
      } catch (e: IOException) {
        e.rethrowInterrupt()
        Problem(e.message ?: e.javaClass.simpleName, Cause.PROPEL, detailsOf(e))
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
}

/** This recipe, after the user has said on the command line that they accept the EULA. */
internal fun PropelToml.withEula(): PropelToml = copy(server = server.copy(eula = true))
