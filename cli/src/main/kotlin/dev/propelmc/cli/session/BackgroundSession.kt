package dev.propelmc.cli.session

import dev.propelmc.cli.commands.CommandFailed
import dev.propelmc.cli.commands.Detach
import dev.propelmc.cli.commands.INTERNAL
import dev.propelmc.cli.util.Platform
import dev.propelmc.cli.util.TimeLimit
import java.io.File
import java.io.IOException
import java.lang.ProcessBuilder.Redirect
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/**
 * `propel dev` as a program of its own, which goes on when this one and its terminal are gone. What
 * it says goes to [show] for as long as this waits for it, and to its [SessionLog] always.
 */
internal class BackgroundSession(
    private val projectDir: File,
    private val command: List<String>,
    private val show: (String) -> Unit,
) {
  /**
   * How it went: [session] is ready, or still working, or has ended with [exitCode]. Or it was
   * ready, and goes on with the [trouble][SessionRecord.trouble] of a save that came right after.
   */
  class Start(val session: SessionRecord?, val exitCode: Int)

  private val said = LineReader()

  /**
   * Starts it and waits until it is ready, or until [limit] is over: then it goes on without
   * anybody waiting. If its first round comes to nothing, it ends by itself in either case
   * ([dev.propelmc.cli.commands.DevOptions.inBackground]).
   */
  fun start(limit: TimeLimit = TimeLimit()): Start {
    if (!forgetLast()) return Start(null, Detach.RUNS_ALREADY)
    val program =
        ProcessBuilder(command).directory(projectDir).redirectOutput(Redirect.DISCARD).start()
    program.outputStream.close()
    val cancel = Thread({ end(program) }, "background-session-cancel")
    Runtime.getRuntime().addShutdownHook(cancel)
    val session = firstRest(program, limit)
    try {
      Runtime.getRuntime().removeShutdownHook(cancel)
    } catch (_: IllegalStateException) {
      cancel.join() // Ctrl-C has ended both, and the exit code is the signal's.
      Thread.sleep(Long.MAX_VALUE)
    }
    return Start(session, if (session == null) program.waitFor() else 0)
  }

  /**
   * Clears what the last one has said of itself. One that was killed may have had the id of the
   * process that is started now: in a container, they are the same each time. False when a session
   * runs here.
   */
  private fun forgetLast(): Boolean =
      try {
        SessionLock.take(projectDir)?.use { SessionRecord.clear(projectDir) } != null
      } catch (e: IOException) {
        throw CommandFailed(INTERNAL, "Cannot write to .propel: ${e.message}").because(e)
      }

  /** Null when it has ended before. */
  private fun firstRest(program: Process, limit: TimeLimit): SessionRecord? {
    val beginning = TimeLimit(BEGIN_MS)
    while (true) {
      // Both before what it says is read, which has all of that then.
      val isOver = !program.isAlive
      val session = recordOf(program)
      showWhatCame(program)
      if (isOver) return null
      if (session?.working == false) {
        settled(program, session, limit)?.let {
          return it
        }
      }
      // Whoever asks next is to find it, so it has the time to begin.
      if (limit.isOver && (session != null || beginning.isOver)) {
        return SessionRecord(working = true, doing = session?.doing)
      }
      Thread.sleep(LOOK_MS)
    }
  }

  /**
   * The [session] at rest if it is one that goes on. One with a trouble was ready before, and says
   * so once more when it is asked. Or it is on its way out, as with a world that it could not save:
   * then it does not answer, and this is null.
   */
  private fun settled(program: Process, session: SessionRecord, limit: TimeLimit): SessionRecord? {
    if (session.trouble == null) return session
    if (session.startProblem != null) return null
    return try {
      RunningSession(projectDir).now(limit).takeIf { it.pid == program.pid() && !it.working }
    } catch (_: NoServerException) {
      null
    }
  }

  private fun showWhatCame(program: Process) = said.from(program.errorStream).forEach(show)

  /** Another one's may be there when that was faster. */
  private fun recordOf(program: Process) =
      SessionRecord.read(projectDir)?.takeIf { it.pid == program.pid() }

  private fun end(program: Process) {
    if (recordOf(program) != null) {
      try {
        RunningSession(projectDir).stop()
      } catch (_: NoServerException) {
        // It is ending already, or never will by itself.
      }
    }
    // By its handle: `program.destroy()` closes what it says as well, which is still to be read.
    program.toHandle().destroy()
    if (!program.waitFor(END_MS, TimeUnit.MILLISECONDS)) program.toHandle().destroyForcibly()
  }

  companion object {
    private const val LOOK_MS = 50L
    private const val END_MS = 30_000L

    /** What it takes at the most until it says anything of itself, unless it hangs. */
    private const val BEGIN_MS = 10_000L

    /**
     * What runs this program again with [args], out of the reach of the terminal: `setsid` has it
     * begin a session of its own, for which macOS only has Perl. Without either it still goes on
     * when the terminal is closed, but whoever ends everything that a script has started also ends
     * it. On Windows, `javaw` has no part in the console.
     */
    fun commandFor(args: List<String>, path: String? = System.getenv("PATH")): List<String> {
      val java = if (Platform.isWindows) "javaw.exe" else "java"
      return detachedBy(path) +
          Path.of(System.getProperty("java.home"), "bin", java).toString() +
          // As the launchers have it, and with the encoding that its output is read in.
          listOf("--enable-native-access=ALL-UNNAMED", "-Dstderr.encoding=UTF-8") +
          "-D${Platform.NO_TERMINAL}=true" +
          listOf("-cp", System.getProperty("java.class.path"), "dev.propelmc.cli.PropelDevKt") +
          args
    }

    private fun detachedBy(path: String?): List<String> {
      if (Platform.isWindows) return emptyList()
      fun find(name: String) = Platform.onPath(path, name).firstOrNull(Files::isExecutable)
      find("setsid")?.let {
        return listOf("$it")
      }
      val perl = find("perl") ?: return emptyList()
      return listOf("$perl", "-MPOSIX=setsid", "-e", "setsid(); exec { \$ARGV[0] } @ARGV; die $!")
    }
  }
}
