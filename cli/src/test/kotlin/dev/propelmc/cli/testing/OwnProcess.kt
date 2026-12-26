package dev.propelmc.cli.testing

import com.github.ajalt.clikt.core.ProgramResult
import dev.propelmc.cli.commands.CommandFailed
import dev.propelmc.cli.commands.Detach
import dev.propelmc.cli.commands.DevOptions
import dev.propelmc.cli.commands.ExitCodes
import dev.propelmc.cli.commands.StartInBackground
import dev.propelmc.cli.commands.runSession
import dev.propelmc.cli.config.PropelTomlReader
import dev.propelmc.cli.config.RequestedMode
import dev.propelmc.cli.server.DevCache
import dev.propelmc.cli.session.AlreadyRuns
import dev.propelmc.cli.session.BackgroundSession
import dev.propelmc.cli.session.LookRequests
import dev.propelmc.cli.session.RoundProblem
import dev.propelmc.cli.session.SessionLimits
import dev.propelmc.cli.session.SessionLock
import dev.propelmc.cli.session.SessionRecord
import dev.propelmc.cli.session.SessionServices
import dev.propelmc.cli.ui.AnsiTerminal
import dev.propelmc.cli.ui.InteractivePrompts
import dev.propelmc.cli.ui.TerminalUI
import dev.propelmc.cli.util.Platform
import dev.propelmc.cli.util.TimeLimit
import java.io.File
import java.lang.ProcessBuilder.Redirect
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import kotlin.system.exitProcess

/**
 * Runs an object with a `main` in a JVM of its own: for how a program ends, and for the terminal
 * that it is on. [input] and [errors] are pipes where they are null.
 */
internal fun startMain(
    main: Any,
    vararg args: String,
    input: File? = null,
    errors: File? = null,
): Process =
    ProcessBuilder(commandOf(main, *args))
        .redirectInput(input?.let(Redirect::from) ?: Redirect.PIPE)
        .redirectError(errors?.let(Redirect::to) ?: Redirect.PIPE)
        .start()

internal fun commandOf(main: Any, vararg args: String): List<String> {
  val java = Path.of(System.getProperty("java.home"), "bin", "java").toString()
  val options = listOf("--enable-native-access=ALL-UNNAMED", "-Xmx256m", "-XX:TieredStopAtLevel=1")
  val classPath = listOf("-cp", System.getProperty("java.class.path"), main.javaClass.name)
  return cleanedUpAfter(listOf(java) + options + classPath + args)
}

/**
 * [command], which runs Java, with a temporary folder that goes as the tests end. A program that is
 * killed removes nothing there itself: neither its socket nor the libraries that it unpacked.
 */
internal fun cleanedUpAfter(command: List<String>): List<String> {
  val options = command.indexOf("-cp")
  return command.take(options) + "-Djava.io.tmpdir=$tempOfPrograms" + command.drop(options)
}

/** With a short name, as there will be sockets in it. */
private val tempOfPrograms: Path by lazy {
  Files.createTempDirectory("p").also {
    Runtime.getRuntime().addShutdownHook(Thread { it.toFile().deleteRecursively() })
  }
}

/** Prints whether it takes its streams for a terminal. */
internal object TerminalQuestion {
  @JvmStatic fun main(args: Array<String>) = println(Platform.isTerminal)
}

/**
 * A session in the project `args[0]`, with a cache in `args[1]`, that does the [Thing] `args[2]`.
 */
internal object SessionOfItsOwn {
  enum class Thing {
    GO_WELL,

    /** The project does not compile. */
    BUILD_FAILS,

    /** Its snapshot is never done. */
    TAKE_FOREVER,

    /**
     * Its server never answers when the world is to be saved, which it says half a second later.
     */
    LOSE_ITS_WORLD,
  }

  @JvmStatic
  fun main(args: Array<String>) {
    Session().run(File(args[0]), Path.of(args[1]), Thing.valueOf(args[2]))
    exitProcess(0) // As the program ends when nothing is left to do.
  }

  private class Session : SessionTestBase() {
    override val limits = SessionLimits(finalSaveMs = 500, watchMs = 50)

    fun run(directory: File, cache: Path, thing: Thing) {
      temp = directory
      cacheDir = cache
      setUpProject()
      when (thing) {
        Thing.GO_WELL -> Unit
        Thing.BUILD_FAILS -> gradle.compiles = false
        Thing.TAKE_FOREVER -> host.buildGate = CountDownLatch(1)
        Thing.LOSE_ITS_WORLD -> host.behavior = FakeCompanion.Behavior(ignores = "pullDelta")
      }
      val terminal = AnsiTerminal()
      val recipe = PropelTomlReader.readProject(project)
      val options =
          DevOptions(project, recipe, RequestedMode.AUTO, false, true, null, 0, inBackground = true)
      val services =
          SessionServices(gradle, { host.client() }, embedded, limits, DevCache(cacheDir), tuning)
      try {
        runSession(options, TerminalUI(terminal), InteractivePrompts(terminal), services) {
          // A signal's thread may always come late, and here it does.
          if (Thread.currentThread().name != "main") Thread.sleep(LATE_MS)
          exitProcess(it)
        }
      } catch (_: AlreadyRuns) {
        exitProcess(Detach.RUNS_ALREADY)
      } catch (e: CommandFailed) {
        System.err.println(e.toJson())
        exitProcess(ExitCodes.of(e.code))
      }
    }
  }

  private const val LATE_MS = 500L
}

/** Says that it is [DOING] something in the project `args[0]`, and nothing else ever. */
internal object BusySession {
  const val DOING = "Preparing the snapshot"

  @JvmStatic
  fun main(args: Array<String>) {
    SessionRecord.Keeper(File(args[0]), TerminalUI(AnsiTerminal()), port = 0)
        .write(SessionRecord(working = true, doing = DOING))
    Thread.sleep(Long.MAX_VALUE)
  }
}

/** Says whether there is a record of a session in the project `args[0]` as it begins. */
internal object RecordQuestion {
  @JvmStatic
  fun main(args: Array<String>) = System.err.println(SessionRecord.read(File(args[0])) != null)
}

/** Says for a while that the world in the project `args[0]` is lost, and ends with 3. */
internal object LostSession {
  @JvmStatic
  fun main(args: Array<String>) {
    val problem = RoundProblem(RoundProblem.FLUSH_FAILED, "The world could not be saved")
    SessionRecord.Keeper(File(args[0]), TerminalUI(AnsiTerminal()), port = 0)
        .write(SessionRecord(problem = problem))
    Thread.sleep(300)
    exitProcess(3)
  }
}

/** A session in the project `args[0]` that was ready, and whose last save does not build. */
internal object BrokenSession {
  @JvmStatic
  fun main(args: Array<String>) {
    val project = File(args[0])
    val problem = RoundProblem(RoundProblem.BUILD_FAILED, "The last build failed")
    val requests = LookRequests { true }.apply { start() }
    SessionLock.take(project).use {
      SessionRecord.Keeper(project, TerminalUI(AnsiTerminal()), requests.port)
          .write(SessionRecord(server = "ins_1", problem = problem))
      Thread.sleep(Long.MAX_VALUE)
    }
  }
}

/**
 * `propel dev --detach --json` in `args[0]`, with the program `args[1]` and what follows as the
 * session. It shows what that says as well.
 */
internal object StartOfASession {
  @JvmStatic
  fun main(args: Array<String>) {
    val start: StartInBackground = { directory, _, limit, show ->
      BackgroundSession(directory, args.drop(1)) {
            System.err.println(it)
            show(it)
          }
          .start(limit)
    }
    try {
      Detach(TerminalUI(AnsiTerminal()), File(args[0]), start) {}
          .run(emptyList(), emptyMap(), TimeLimit()) {}
    } catch (e: ProgramResult) {
      exitProcess(e.statusCode)
    }
  }
}
