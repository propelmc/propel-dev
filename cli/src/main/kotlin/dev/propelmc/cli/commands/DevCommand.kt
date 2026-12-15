package dev.propelmc.cli.commands

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.core.subcommands
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.enum
import com.github.ajalt.clikt.parameters.types.int
import com.github.ajalt.clikt.parameters.types.long
import com.github.ajalt.clikt.parameters.types.restrictTo
import dev.propelmc.cli.Versions
import dev.propelmc.cli.config.PropelToml
import dev.propelmc.cli.config.PropelTomlException
import dev.propelmc.cli.config.PropelTomlReader
import dev.propelmc.cli.config.RequestedMode
import dev.propelmc.cli.gradle.PaperVersionDetector
import dev.propelmc.cli.ui.InteractivePrompts
import dev.propelmc.cli.ui.TerminalUI
import dev.propelmc.cli.watch.FileWatcher
import java.io.File

/** What `propel dev` was asked for. [recipe] is null in a project without a `propel.toml`. */
internal data class DevOptions(
    val projectDir: File,
    val recipe: PropelToml?,
    val mode: RequestedMode,
    val freshWorld: Boolean,
    val instant: Boolean,
    /** The host port players join on, or null to let Propel pick one. */
    val port: Int?,
    val debounceMs: Long,
)

/**
 * `propel dev`: the dev session, and the parent of `dev init` and `dev clean`. Reads and checks
 * everything the session needs, then hands over to [startSession].
 */
internal class DevCommand(
    private val ui: TerminalUI,
    prompts: InteractivePrompts,
    private val startSession: (DevOptions) -> Unit = { sessionPending(ui) },
) : CliktCommand(name = "dev") {
  override val invokeWithoutSubcommand = true

  private val freshWorld by
      option("--fresh-world", help = "Start the dev world over from its seed").flag()
  private val noInstant by
      option("--no-instant", help = "Restart the server for every change, even in method bodies")
          .flag()
  private val port by
      option("--port", help = "Port to join the server on (default: one Propel picks)")
          .int()
          .restrictTo(1..MAX_PORT)
  private val debounce by
      option("--debounce", help = "Quiet time after a save before rebuilding, in milliseconds")
          .long()
          .restrictTo(0L..MAX_DEBOUNCE_MS)
          .default(FileWatcher.DEFAULT_DEBOUNCE_MS)
  private val mode by
      option("--mode", help = "native makes the plugin part of the server's own startup")
          .enum<RequestedMode> { it.name.lowercase() }
          .default(RequestedMode.AUTO)

  init {
    subcommands(InitCommand(ui, prompts), CleanCommand(ui, prompts))
  }

  override fun help(context: Context) = "Start the dev server and reload on every save"

  override fun run() {
    if (currentContext.invokedSubcommand != null) return
    try {
      ui.header(Versions.propelDev())
      val projectDir = File(System.getProperty("user.dir"))
      val options =
          DevOptions(
              projectDir = projectDir,
              recipe = readRecipe(projectDir),
              mode = mode,
              freshWorld = freshWorld,
              instant = !noInstant,
              port = port,
              debounceMs = debounce,
          )
      describe(options)
      startSession(options)
    } finally {
      ui.endView()
    }
  }

  private fun readRecipe(projectDir: File): PropelToml? {
    val recipe =
        try {
          PropelTomlReader.readProject(projectDir)
        } catch (e: PropelTomlException) {
          ui.block {
            error("${e.origin} has ${if (e.problems.size == 1) "a problem" else "problems"}")
            e.problems.forEach { status(it) }
          }
          throw ProgramResult(1)
        }
    if (recipe?.server?.eula == false) {
      ui.block {
        error("The Minecraft EULA is not accepted")
        eulaReminder()
      }
      throw ProgramResult(1)
    }
    return recipe
  }

  private fun describe(options: DevOptions) {
    ui.block {
      val recipe = options.recipe
      if (recipe != null) {
        info("Server:", recipe.server.type)
        info("World:", recipe.levelName)
      } else {
        PaperVersionDetector.detect(options.projectDir)?.let { info("Server:", "paper@$it") }
        status("Tip: run 'propel dev init' to save a reproducible propel.toml")
      }
    }
  }

  private companion object {
    const val MAX_PORT = 65_535
    const val MAX_DEBOUNCE_MS = 60_000L

    fun sessionPending(ui: TerminalUI): Nothing {
      ui.block {
        error("This build of propel-dev cannot run a dev session yet (pending milestone M3)")
        status("The project's configuration was read without problems")
        status("'propel create', 'propel dev init' and 'propel dev clean' work")
      }
      throw ProgramResult(1)
    }
  }
}
