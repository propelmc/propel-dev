package dev.propelmc.cli.commands

import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.core.context
import com.github.ajalt.clikt.core.subcommands
import com.github.ajalt.clikt.output.MordantHelpFormatter
import com.github.ajalt.clikt.parameters.options.check
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.enum
import com.github.ajalt.clikt.parameters.types.int
import com.github.ajalt.clikt.parameters.types.restrictTo
import com.github.ajalt.mordant.rendering.TextColors
import com.github.ajalt.mordant.rendering.TextStyles
import dev.propelmc.cli.Versions
import dev.propelmc.cli.config.HumanDuration
import dev.propelmc.cli.config.PropelToml
import dev.propelmc.cli.config.RequestedMode
import dev.propelmc.cli.gradle.GradleBridge
import dev.propelmc.cli.gradle.PaperVersionDetector
import dev.propelmc.cli.propel.PropelApiException
import dev.propelmc.cli.propel.PropelClient
import dev.propelmc.cli.propel.PropelConnection
import dev.propelmc.cli.propel.PropelEnvironment
import dev.propelmc.cli.session.AlreadyRuns
import dev.propelmc.cli.session.BackgroundLayerWarmer
import dev.propelmc.cli.session.BackgroundSession
import dev.propelmc.cli.session.EarlyStart
import dev.propelmc.cli.session.EulaRecord
import dev.propelmc.cli.session.PropelDevSession
import dev.propelmc.cli.session.SessionLock
import dev.propelmc.cli.session.SessionOptions
import dev.propelmc.cli.session.SessionServices
import dev.propelmc.cli.ui.InteractivePrompts
import dev.propelmc.cli.ui.TerminalUI
import dev.propelmc.cli.util.TimeLimit
import dev.propelmc.cli.watch.FileWatcher
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.system.exitProcess
import sun.misc.Signal

/** What `propel dev` was asked for. [recipe] is null in a project without a `propel.toml`. */
internal data class DevOptions(
    val projectDir: File,
    val recipe: PropelToml?,
    val mode: RequestedMode,
    val freshWorld: Boolean,
    val instant: Boolean,
    /**
     * The host port that players are to join on, or null without a word on the command line. One
     * under `[dev]` in the [recipe] is only tried.
     */
    val port: Int?,
    val debounceMs: Long,
    /** Whether the user has accepted the Minecraft EULA on the command line. */
    val eula: Boolean = false,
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
    /** Whether `--detach` has started it, which is told how the first round went. */
    val inBackground: Boolean = false,
)

/**
 * The program: `propel dev` runs `propel-dev` with what follows `dev` (`propel dev new x` is
 * `propel-dev new x`), so this is `propel dev` itself. Without a subcommand it is the dev session:
 * reads and checks everything the session needs, then hands over to [startSession], which returns
 * when it is over. With `--detach` another program is the session, unless one runs already
 * ([Detach]). `new`, `init`, `clean`, `exec`, `status`, `reload`, `stop`, `logs`, `warm` and `help`
 * are its subcommands, and `--doctor` is what `propel doctor` asks of it ([Doctor]).
 */
internal class DevCommand(
    ui: TerminalUI,
    private val prompts: InteractivePrompts,
    environment: PropelEnvironment = PropelEnvironment(),
    propel: ((String) -> Unit) -> PropelClient = PropelConnection(environment)::open,
    private val services: SetupServices = SetupServices(WarmUp(ui, propel, environment)),
    private val doctor: () -> Doctor = { Doctor(File(System.getProperty("user.dir"))) },
    private val startInBackground: StartInBackground = { directory, args, limit, show ->
      BackgroundSession(directory, BackgroundSession.commandFor(args), show).start(limit)
    },
    private val startSession: (DevOptions) -> Unit = {
      runSession(it, ui, prompts, SessionServices(GradleBridge(it.projectDir, ui), propel))
    },
) : PropelCommand("propel dev", ui, environment) {
  override val invokeWithoutSubcommand = true
  override val answersInJson
    get() = checkUp || detach || isDetached

  private val checkUp by
      option("--doctor", help = "Check that Propel Dev can work here, and exit").flag()
  private val detach by
      option(
              Detach.OPTION,
              help = "Have it run in the background, and return once the server is ready",
          )
          .flag()

  private val timeout by
      durationOption("--timeout", "How long to wait with --detach (default: no limit)")

  /** What [detach] starts has this instead. */
  private val isDetached by option(Detach.IS_DETACHED, hidden = true).flag()
  private val freshWorld by
      option("--fresh-world", help = "Start the dev world and all data over first").flag()
  private val noInstant by
      option("--no-instant", help = "Restart the server for every change, even in method bodies")
          .flag()
  private val refresh by
      option(
              "--refresh",
              help =
                  "Take Paper's newest build into propel.toml, get published plugins again whose " +
                      "file was replaced, and retry a test player who could not join",
          )
          .flag()
  private val noLayers by
      option(
              "--no-layers",
              help = "Build the server as a whole, rather than on one that all projects share",
          )
          .flag()
  private val port by
      option(
              "--port",
              help = "Port to join the server on (default: [dev] in propel.toml, else any)",
          )
          .int()
          .restrictTo(1..MAX_PORT)
  private val debounce by
      durationOption("--debounce", "Quiet time after a save before rebuilding (default: 300ms)")
          .default(FileWatcher.DEFAULT_DEBOUNCE_MS)
          .check({ "${HumanDuration(it)} is too long, 1m is the most" }) { it <= MAX_DEBOUNCE_MS }
  private val mode by
      option("--mode", help = "native makes the plugin part of the server's own startup")
          .enum<RequestedMode>(key = RequestedMode::toString)
  private val eula by eulaOption()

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
    subcommands(
        NewCommand(ui, prompts, environment, services),
        InitCommand(ui, prompts, environment, services),
        CleanCommand(ui, prompts, environment),
        ExecCommand(ui, environment) { propel {} },
        StatusCommand(ui, environment),
        ReloadCommand(ui, environment),
        StopCommand(ui, environment),
        LogsCommand(ui, environment),
        WarmCommand(ui, environment, services),
        HelpCommand(ui, environment, ::parseArguments),
    )
  }

  override fun help(context: Context) =
      "Live development of Minecraft plugins: start the dev server and reload on every save. For " +
          "repeatable runs, CI and clean servers: 'propel box'."

  override fun act() {
    if (checkUp) {
      val code = doctor().run(ui, inJson)
      if (code != 0) throw ProgramResult(code)
    } else session()
  }

  private fun session() {
    val limit = limit()
    if (detach && inJson) ui.quiet = true // Its answer and an error are all that is printed.
    if (!isDetached) ui.header(Versions.propelDev())
    val projectDir = File(System.getProperty("user.dir"))
    requirePlugin(projectDir)
    if (detach) return detach(projectDir, limit)
    try {
      if (isDetached && SessionLock.isHeld(projectDir)) throw AlreadyRuns(projectDir)
      run(projectDir)
    } catch (e: AlreadyRuns) {
      throw if (isDetached) ProgramResult(Detach.RUNS_ALREADY) else e
    }
  }

  private fun limit(): TimeLimit {
    if (timeout != null && !detach && !isDetached) {
      throw CommandFailed(PropelApiException.INVALID_ARGUMENT, "--timeout only goes with --detach")
    }
    return TimeLimit(timeout)
  }

  private fun detach(projectDir: File, limit: TimeLimit) {
    val typed = arguments.map { it.substringBefore('=') }
    val asked = SessionOptions.of(options(projectDir, null)).filterKeys { it in typed }
    val printError = { error: String -> echo(error, err = true) }.takeIf { inJson }
    Detach(ui, projectDir, startInBackground, printError).run(arguments, asked, limit) {
      requireEula(projectDir, readRecipe(projectDir))
    }
  }

  private fun run(projectDir: File) {
    val declared = readRecipe(projectDir)
    requireEula(projectDir, declared)
    val recipe =
        declared
            ?.let { if (refresh) refreshed(projectDir, it) else it }
            ?.let { if (eula) it.withEula() else it }
    val options = options(projectDir, recipe)
    describe(options)
    startSession(options)
  }

  private fun options(projectDir: File, recipe: PropelToml?) =
      DevOptions(
          projectDir = projectDir,
          recipe = recipe,
          mode = mode ?: recipe?.dev?.mode ?: RequestedMode.AUTO,
          freshWorld = freshWorld,
          instant = !noInstant,
          port = port,
          debounceMs = debounce,
          eula = eula,
          parallelStart = EarlyStart.isWanted(environment::variable),
          layered = !noLayers && Switches.wantsLayers(environment),
          refreshBase = refresh,
          smartCold = BackgroundLayerWarmer.isWanted(environment::variable),
          inBackground = isDetached,
      )

  /** Not under a session that runs: it would take the new recipe, and this one ends right after. */
  private fun refreshed(projectDir: File, recipe: PropelToml): PropelToml {
    if (SessionLock.isHeld(projectDir)) throw AlreadyRuns(projectDir)
    return services.refreshed(ui, projectDir, recipe)
  }

  /**
   * Without a [recipe] to say so, the user is asked once, and a yes is remembered. So is `--eula`
   * there.
   */
  private fun requireEula(projectDir: File, recipe: PropelToml?) {
    if (recipe != null) {
      if (!eula && recipe.server.eula != true) throw eulaNotAccepted()
      return
    }
    if (EulaRecord.isAccepted(projectDir)) return
    if (!eula) askForEula()
    try {
      EulaRecord.accept(projectDir)
    } catch (e: IOException) {
      val problem = "Could not remember that the EULA is accepted: ${e.message}"
      throw CommandFailed(INTERNAL, problem).because(e)
    }
  }

  private fun askForEula() {
    if (inJson || !prompts.isInteractive) throw eulaNotAccepted()
    if (!prompts.askForEula()) throw CommandFailed(CANCELLED, NO_EULA, listOf(EULA_HINT))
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
    const val NO_EULA = "No server starts without the Minecraft EULA"
  }
}

/**
 * Runs a session until somebody stops it, which is when it saves the world, and ends the program.
 * Ctrl-C is the way to end one, and so no failure.
 */
internal fun runSession(
    options: DevOptions,
    ui: TerminalUI,
    prompts: InteractivePrompts,
    services: SessionServices,
    exit: (Int) -> Unit = ::exitProcess,
) {
  lateinit var session: PropelDevSession
  val isKilled = AtomicBoolean()
  fun end() {
    val endedWell = session.stop()
    exit(
        when {
          isKilled.get() -> ExitCodes.TERMINATED
          endedWell -> 0
          else -> ExitCodes.CANCELLED
        }
    )
  }
  session = PropelDevSession(options, ui, prompts, services, ::end)
  Signal.handle(Signal("INT")) { end() }
  // Not left to the hook below: JLine closes the terminal in one of its own, at the same time, and
  // the session still has things to say.
  Signal.handle(Signal("TERM")) {
    isKilled.set(true)
    end()
  }
  // For whatever else ends the program, such as a terminal that is closed.
  Runtime.getRuntime().addShutdownHook(Thread(session::stop, "session-stop"))
  session.run()
  // The signal's thread may not have come as far, and without a word the program ends with 0.
  end()
}
