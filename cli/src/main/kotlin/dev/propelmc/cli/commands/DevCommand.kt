package dev.propelmc.cli.commands

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.MultiUsageError
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.core.UsageError
import com.github.ajalt.clikt.core.context
import com.github.ajalt.clikt.core.parse
import com.github.ajalt.clikt.core.subcommands
import com.github.ajalt.clikt.output.MordantHelpFormatter
import com.github.ajalt.clikt.output.ParameterFormatter
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.options.versionOption
import com.github.ajalt.clikt.parameters.types.enum
import com.github.ajalt.clikt.parameters.types.int
import com.github.ajalt.clikt.parameters.types.long
import com.github.ajalt.clikt.parameters.types.restrictTo
import com.github.ajalt.mordant.rendering.TextColors
import com.github.ajalt.mordant.rendering.TextStyles
import dev.propelmc.cli.Versions
import dev.propelmc.cli.config.PropelToml
import dev.propelmc.cli.config.RequestedMode
import dev.propelmc.cli.gradle.GradleBridge
import dev.propelmc.cli.gradle.PaperVersionDetector
import dev.propelmc.cli.gradle.ProjectFiles
import dev.propelmc.cli.propel.PropelEnvironment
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
import kotlin.system.exitProcess
import sun.misc.Signal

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
     * the one that projects share be made once it runs. The next sessions then start from the
     * former for as long as nothing in it changes.
     */
    val smartCold: Boolean = true,
)

/**
 * The program: `propel dev` runs `propel-dev` with what follows `dev` (`propel dev new x` is
 * `propel-dev new x`), so this is `propel dev` itself. Without a subcommand it is the dev session:
 * reads and checks everything the session needs, then hands over to [startSession], which returns
 * when it is over. `new`, `init`, `clean`, `exec` and `warm` are its subcommands, and `--doctor` is
 * what `propel doctor` asks of it ([Doctor]).
 */
internal class DevCommand(
    private val ui: TerminalUI,
    private val prompts: InteractivePrompts,
    private val environment: Map<String, String> = System.getenv(),
    services: SetupServices = SetupServices(WarmUp(ui, environment = environment)),
    private val doctor: () -> Doctor = { Doctor(File(System.getProperty("user.dir"))) },
    private val startSession: (DevOptions) -> Unit = { runSession(it, ui, prompts) },
) : CliktCommand(name = "propel dev") {
  override val invokeWithoutSubcommand = true

  private val checkUp by
      option("--doctor", help = "Check that Propel Dev can work here, and exit").flag()
  private val json by option("--json", help = "With --doctor: answer in JSON").flag()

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
    context {
      helpFormatter = { ctx ->
        object : MordantHelpFormatter(ctx) {
          override fun styleSectionTitle(title: String) = (TextColors.cyan + TextStyles.bold)(title)

          override fun styleUsageTitle(title: String) = (TextColors.cyan + TextStyles.bold)(title)

          override fun styleOptionName(name: String) = TextColors.brightWhite(name)

          override fun styleSubcommandName(name: String) = TextColors.brightWhite(name)

          override fun styleMetavar(metavar: String) = TextColors.cyan(metavar)
        }
      }
    }
    // No completion option: Clikt would name its functions after "propel dev", which no shell
    // takes, and `propel dev …` is `propel`'s to complete.
    versionOption(Versions.propelDev(), message = { "propel-dev $it" })
    subcommands(
        NewCommand(ui, prompts, services = services),
        InitCommand(ui, prompts, services),
        CleanCommand(ui, prompts),
        ExecCommand(ui, environment),
        WarmCommand(ui, services),
    )
  }

  /**
   * What `main` runs. Arguments that `exec` does not take end as everything else that is wrong with
   * them does, for scripts to tell.
   */
  fun parseArguments(args: List<String>) {
    try {
      parse(args)
    } catch (e: UsageError) {
      // Several at once come in one that belongs to no command.
      val all = listOf(e) + (e as? MultiUsageError)?.errors.orEmpty()
      val exec = all.firstNotNullOfOrNull { it.context?.command as? ExecCommand } ?: throw e
      exec.refuse(e.formatMessage(exec.currentContext.localization, ParameterFormatter.Plain), args)
    }
  }

  override fun help(context: Context) =
      "Live development of Minecraft plugins: start the dev server and reload on every save"

  override fun run() {
    val asJson = json || PropelEnvironment(environment::get).json
    when {
      currentContext.invokedSubcommand != null ->
          if (checkUp || json) throw UsageError("--doctor and --json go before no subcommand")
      checkUp -> checkUp(asJson)
      asJson -> throw UsageError("--json goes with --doctor: the dev session has no JSON output")
      else -> session()
    }
  }

  /** `--doctor`: ends with 1 when a check failed. */
  private fun checkUp(asJson: Boolean) {
    val code = doctor().run(ui, asJson)
    if (code != 0) throw ProgramResult(code)
  }

  private fun session() {
    try {
      ui.header(Versions.propelDev())
      val projectDir = File(System.getProperty("user.dir"))
      if (!ProjectFiles.isGradleProject(projectDir)) {
        ui.fail("There is no Gradle project in this directory", ProjectFiles.wayOut(projectDir))
      }
      if (ProjectFiles.isAbovePlugins(projectDir)) {
        ui.fail("There is no plugin in this project", ProjectFiles.wayOut(projectDir))
      }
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
              layered = !noLayered && Switches.wantsLayers(environment),
              refreshBase = Switches.wantsNewBase(environment),
              smartCold = BackgroundLayerWarmer.isWanted(environment),
          )
      describe(options)
      startSession(options)
    } finally {
      ui.endView()
    }
  }

  private fun readRecipe(projectDir: File): PropelToml? {
    val recipe = ui.readRecipe(projectDir)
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
    if (ui.quiet) return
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
  }
}

/**
 * Runs a session until the program ends, which is when it saves the world. Ctrl-C is the way to end
 * one, and so no failure. Whatever else ends the program does so with its own exit code: a SIGTERM
 * with 143.
 */
internal fun runSession(
    options: DevOptions,
    ui: TerminalUI,
    prompts: InteractivePrompts,
    services: SessionServices = SessionServices(GradleBridge(options.projectDir, ui)),
    exit: (Int) -> Unit = ::exitProcess,
) {
  val session = PropelDevSession(options, ui, prompts, services)
  Runtime.getRuntime().addShutdownHook(Thread(session::stop, "session-stop"))
  Signal.handle(Signal("INT")) { exit(if (session.stop()) 0 else EXIT_CANCELLED) }
  try {
    session.run()
  } catch (e: SessionFailedException) {
    ui.fail(e.message.orEmpty(), e.hints)
  }
}
