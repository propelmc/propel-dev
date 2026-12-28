package dev.propelmc.cli.commands

import com.github.ajalt.clikt.core.ProgramResult
import com.google.gson.JsonObject
import dev.propelmc.cli.propel.PropelApiException
import dev.propelmc.cli.session.BackgroundSession
import dev.propelmc.cli.session.NoServerException
import dev.propelmc.cli.session.NoServerException.Companion.START_AGAIN
import dev.propelmc.cli.session.RoundProblem
import dev.propelmc.cli.session.RunningSession
import dev.propelmc.cli.session.SessionLock
import dev.propelmc.cli.session.SessionOptions
import dev.propelmc.cli.session.SessionRecord
import dev.propelmc.cli.ui.TerminalUI
import dev.propelmc.cli.util.TimeLimit
import java.io.File

/** Starts a [BackgroundSession] with the arguments of `propel dev`. The tests have another one. */
internal typealias StartInBackground =
    (
        projectDir: File,
        args: List<String>,
        limit: TimeLimit,
        show: (String) -> Unit,
    ) -> BackgroundSession.Start

/**
 * `propel dev --detach`, for whoever types it or runs it in a script: afterwards a session is ready
 * in the project, whether this has started it or somebody else.
 */
internal class Detach(
    private val ui: TerminalUI,
    private val projectDir: File,
    private val startInBackground: StartInBackground,
    /** Takes an error that is JSON already. Null for people, who see what the session says. */
    private val printError: ((String) -> Unit)?,
) {
  /**
   * The answer goes to stdout. [args] are those of this program, and [asked] is what they say of
   * the session ([SessionOptions]). [prepare] asks and checks what a new one needs. When [limit] is
   * over, the session goes on, and this fails.
   */
  fun run(
      args: List<String>,
      asked: Map<String, String>,
      limit: TimeLimit,
      prepare: () -> Unit,
  ) {
    while (true) {
      joined(asked, limit)?.let {
        return tell(it, isNew = false)
      }
      prepare()
      started(args, limit)?.let {
        return tell(it, isNew = true)
      }
    }
  }

  /** Whoever has not started it is not to end it, either. */
  private fun tell(session: SessionRecord, isNew: Boolean) {
    if (printError != null) return ui.data(SessionState(session, isNew).toJson().toString())
    ui.block {
      if (isNew) success("Started. It goes on in the background until 'propel dev stop'")
      else success("'propel dev' runs here already, so nothing was started")
      hint("'propel dev logs -f' shows what it says")
    }
    session.address?.let(ui::data)
  }

  /**
   * The session that runs here, once it is ready. Null when there is none, or when it was ended
   * meanwhile. One that has failed meanwhile would fail again.
   */
  private fun joined(asked: Map<String, String>, limit: TimeLimit): SessionRecord? {
    if (!SessionLock.isHeld(projectDir)) return null
    val session = RunningSession(projectDir)
    return try {
      spin("Waiting for the 'propel dev' that runs here...") {
        val missing = SessionOptions.missing(asked, session.now(limit).options)
        if (missing.isNotEmpty()) throw notWith(missing)
        session.ready(limit)
      }
    } catch (e: NoServerException) {
      if (!e.isNone) throw commandFailed(e, isNew = false)
      null
    }
  }

  private fun notWith(missing: List<String>): CommandFailed {
    val hint =
        if (missing == listOf(SessionOptions.FRESH_WORLD))
            "'propel dev reload --fresh-world' starts its world over"
        else "Do without, or end it first with 'propel dev stop' if it is yours"
    val problem = "'propel dev' runs here already, but not with ${missing.joinToString()}"
    return CommandFailed(PropelApiException.IN_USE, problem, listOf(hint))
  }

  /** Whether the last line that the session said was one of a warning. */
  private var isInWarning = false

  /** Null when somebody else has started one meanwhile. */
  private fun started(args: List<String>, limit: TimeLimit): SessionRecord? {
    SessionRecord.read(projectDir)?.startProblem?.let {
      ui.status("The last one did not get ready: ${it.message}")
    }
    val inBackground = args.map { if (it == OPTION) IS_DETACHED else it }
    val said = mutableListOf<String>()
    val shown = Said()
    val start =
        spin("Starting the session...") {
          startInBackground(projectDir, inBackground, limit) {
            if (isShown(it)) shown.show(it) else said += it
          }
        }
    val session = start.session
    if (session == null && start.exitCode != RUNS_ALREADY) {
      // Then nothing of it is too much, for whoever wanted to hear little as well.
      if (printError == null) said.forEach(shown::show)
      throw ended(start, said)
    }
    session
        ?.let { NoServerException.notReady(it, limit) }
        ?.let { throw commandFailed(it, isNew = true) }
    return session
  }

  /** With `--quiet` only warnings, and what is said of each in the lines below it. */
  private fun isShown(line: String): Boolean {
    val text = line.trimStart()
    val isMore = isInWarning && text.isNotEmpty() && (text[0].isLetterOrDigit() || text[0] == '\'')
    isInWarning = isMore || text.startsWith(TerminalUI.WARNING)
    return printError == null && (!ui.quiet || isInWarning)
  }

  private fun ended(start: BackgroundSession.Start, said: List<String>): Exception {
    // As by `propel dev stop`, whether its world could be saved or not.
    if (start.exitCode == 0 || start.exitCode == ExitCodes.CANCELLED) {
      return CommandFailed(CANCELLED, "It was ended before it was ready")
    }
    // As by a system that has run out of memory.
    if (start.exitCode > KILLED) {
      return endedBadly("The session was killed before it was ready", said)
    }
    if (printError != null) {
      val error = said.lastOrNull { it.startsWith("{") }
      // As where its Java does not even start.
      val silence = "The session has ended and does not say why"
      printError(error ?: return endedBadly(silence, said))
    }
    return ProgramResult(start.exitCode) // It has said why.
  }

  /** With the last that a program would not see otherwise. */
  private fun endedBadly(problem: String, said: List<String>): CommandFailed {
    val details = JsonObject().apply { add("lines", jsonOf(CommandFailed.lastOf(said))) }
    return CommandFailed(INTERNAL, problem, details = details)
  }

  private fun <T> spin(message: String, work: () -> T): T =
      if (printError == null) ui.spin(message, work) else work()

  /** What it says goes above the line that turns, without blank ones at the beginning and end. */
  private inner class Said {
    private var isAny = false
    private var isApart = false

    fun show(line: String) {
      if (line.isEmpty()) isApart = isAny
      else {
        if (isApart) ui.serverLog("")
        ui.serverLog(line)
        isApart = false
        isAny = true
      }
    }
  }

  companion object {
    const val OPTION = "--detach"

    /** What the session in the background has instead, for nobody to type. */
    const val IS_DETACHED = "--detached"

    /** It ends with this, without a word, when another one was faster. Nobody else sees it. */
    const val RUNS_ALREADY = 75

    /** A program that a signal has ended has this and the signal's number as its exit code. */
    private const val KILLED = 128

    /** What it ends with when its first round has come to nothing. */
    fun failed(problem: RoundProblem): CommandFailed {
      val details = JsonObject().apply { add("lines", jsonOf(problem.lines)) }
      return CommandFailed(problem.code, problem.message, listOf(START_AGAIN), details = details)
    }
  }
}
