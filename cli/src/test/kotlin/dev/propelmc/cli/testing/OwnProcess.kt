package dev.propelmc.cli.testing

import dev.propelmc.cli.commands.DevOptions
import dev.propelmc.cli.commands.runSession
import dev.propelmc.cli.config.PropelTomlReader
import dev.propelmc.cli.config.RequestedMode
import dev.propelmc.cli.server.DevCache
import dev.propelmc.cli.session.SessionLimits
import dev.propelmc.cli.session.SessionServices
import dev.propelmc.cli.ui.AnsiTerminal
import dev.propelmc.cli.ui.InteractivePrompts
import dev.propelmc.cli.ui.TerminalUI
import dev.propelmc.cli.util.Platform
import java.io.File
import java.lang.ProcessBuilder.Redirect
import java.nio.file.Path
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
): Process {
  val java = Path.of(System.getProperty("java.home"), "bin", "java").toString()
  val options = listOf("--enable-native-access=ALL-UNNAMED", "-Xmx256m", "-XX:TieredStopAtLevel=1")
  val classPath = listOf("-cp", System.getProperty("java.class.path"), main.javaClass.name)
  return ProcessBuilder(listOf(java) + options + classPath + args)
      .redirectInput(input?.let(Redirect::from) ?: Redirect.PIPE)
      .redirectError(errors?.let(Redirect::to) ?: Redirect.PIPE)
      .start()
}

/** Prints whether it takes its streams for a terminal. */
internal object TerminalQuestion {
  @JvmStatic fun main(args: Array<String>) = println(Platform.isTerminal)
}

/**
 * A session in the project `args[0]`, with a cache in `args[1]`. Its server never answers when the
 * world is to be saved, which it says half a second later.
 */
internal object SessionThatLosesItsWorld {
  @JvmStatic
  fun main(args: Array<String>) {
    Session().run(File(args[0]), Path.of(args[1]))
    exitProcess(0) // As the program ends when nothing is left to do.
  }

  private class Session : SessionTestBase() {
    override val limits = SessionLimits(finalSaveMs = 500, watchMs = 50)

    fun run(directory: File, cache: Path) {
      temp = directory
      cacheDir = cache
      setUpProject()
      host.behavior = FakeCompanion.Behavior(ignores = "pullDelta")
      val terminal = AnsiTerminal()
      val recipe = PropelTomlReader.readProject(project)
      val options = DevOptions(project, recipe, RequestedMode.AUTO, false, true, null, 0)
      val services =
          SessionServices(gradle, { host.client() }, embedded, limits, DevCache(cacheDir), tuning)
      runSession(options, TerminalUI(terminal), InteractivePrompts(terminal), services) {
        // A signal's thread may always come late, and here it does.
        if (Thread.currentThread().name != "main") Thread.sleep(LATE_MS)
        exitProcess(it)
      }
    }
  }

  private const val LATE_MS = 500L
}
