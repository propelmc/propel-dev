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
import dev.propelmc.cli.gradle.GradleBridge
import dev.propelmc.cli.gradle.PaperVersionDetector
import dev.propelmc.cli.session.BackgroundLayerWarmer
import dev.propelmc.cli.session.EarlyStart
import dev.propelmc.cli.session.EulaRecord
import dev.propelmc.cli.session.PropelDevSession
import dev.propelmc.cli.session.SessionFailedException
import dev.propelmc.cli.session.SessionServices
import dev.propelmc.cli.ui.EXIT_CANCELLED
import dev.propelmc.cli.ui.InteractivePrompts
import dev.propelmc.cli.ui.PromptCancelledException
import dev.propelmc.cli.ui.TerminalUI
import dev.propelmc.cli.watch.FileWatcher
import java.io.File
import java.io.IOException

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
    /** Whether the first server may start while Gradle still compiles. */
    val parallelStart: Boolean = true,
    /** Whether to make the base snapshot from a server that other projects share. */
    val layered: Boolean = true,
    /** Whether to ask Propel for the snapshots again, and so for the newest build of Paper. */
    val refreshBase: Boolean = false,
    /**
     * Whether the first server may be built as a whole when no layer is there, which is faster, and
     * the one that projects share be made once it runs.
     */
    val smartCold: Boolean = true,
)

/**
 * `propel dev`: the dev session, and the parent of `dev init`, `dev clean` and `dev warm`. Reads
 * and checks everything the session needs, then hands over to [startSession], which returns when it
 * is over.
 */
internal class DevCommand(
    private val ui: TerminalUI,
    private val prompts: InteractivePrompts,
    private val environment: Map<String, String> = System.getenv(),
    warmUp: WarmUp = WarmUp(ui, environment = environment),
    private val startSession: (DevOptions) -> Unit = { runSession(it, ui, prompts) },
) : CliktCommand(name = "dev") {
  override val invokeWithoutSubcommand = true

  private val freshWorld by
      option("--fresh-world", help = "Start the dev world and all data over first").flag()
  private val noInstant by
      option("--no-instant", help = "Restart the server for every change, even in method bodies")
          .flag()
  private val noLayered by
      option(
              "--no-layered",
              help =
                  "Build a server of the project's own, rather than start from one that all share",
          )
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
    subcommands(
        InitCommand(ui, prompts, warmUp),
        CleanCommand(ui, prompts),
        WarmCommand(ui, warmUp),
    )
  }

  override fun help(context: Context) = "Start the dev server and reload on every save"

  override fun run() {
    if (currentContext.invokedSubcommand != null) return
    try {
      ui.header(Versions.propelDev())
      val projectDir = File(System.getProperty("user.dir"))
      val recipe = readRecipe(projectDir)
      if (recipe == null) requireEula(projectDir)
      val options =
          DevOptions(
              projectDir = projectDir,
              recipe = recipe,
              mode = mode,
              freshWorld = freshWorld,
              instant = !noInstant,
              port = port,
              debounceMs = debounce,
              parallelStart = EarlyStart.isWanted(environment),
              layered = !noLayered && environment[LAYERED] != "0",
              refreshBase = asksForNewBase(environment),
              smartCold = BackgroundLayerWarmer.isWanted(environment),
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
            error(e.headline)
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

  /** Without a `propel.toml` to say so, this asks once and remembers the answer if it is yes. */
  private fun requireEula(projectDir: File) {
    if (EulaRecord.isAccepted(projectDir)) return
    val accepted =
        try {
          prompts.askForEula()
        } catch (_: PromptCancelledException) {
          ui.cancelled()
          throw ProgramResult(EXIT_CANCELLED)
        }
    if (!accepted) {
      ui.block {
        error("The Minecraft EULA is not accepted")
        status("No server starts without it. To accept it, run this again in a terminal, or run")
        status("'propel dev init' and set eula = true in propel.toml ($EULA_URL)")
      }
      throw ProgramResult(1)
    }
    rememberEula(projectDir)
  }

  private fun rememberEula(projectDir: File) {
    try {
      EulaRecord.accept(projectDir)
    } catch (e: IOException) {
      ui.block { error("Could not remember that the EULA is accepted: ${e.message}") }
      throw ProgramResult(1)
    }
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

  companion object {
    private const val MAX_PORT = 65_535
    private const val MAX_DEBOUNCE_MS = 60_000L

    private const val LAYERED = "PROPEL_DEV_LAYERED"
    private const val REFRESH_BASE = "PROPEL_DEV_REFRESH_BASE"

    /** Whether to have Propel look for a newer build of Paper, whatever is there. */
    fun asksForNewBase(environment: Map<String, String>) = environment[REFRESH_BASE] == "1"
  }
}

/** Runs a session until Ctrl-C ends the program, which is when it saves the world. */
internal fun runSession(
    options: DevOptions,
    ui: TerminalUI,
    prompts: InteractivePrompts,
    services: SessionServices = SessionServices(GradleBridge(options.projectDir, ui)),
) {
  val session = PropelDevSession(options, ui, prompts, services)
  Runtime.getRuntime().addShutdownHook(Thread(session::stop, "session-stop"))
  try {
    session.run()
  } catch (e: SessionFailedException) {
    ui.block {
      error(e.message.orEmpty())
      e.hints.forEach { status(it) }
    }
    throw ProgramResult(1)
  }
}
