package dev.propelmc.cli.commands

import com.github.ajalt.clikt.core.ProgramResult
import com.google.gson.JsonObject
import dev.propelmc.cli.propel.PropelApiException
import dev.propelmc.cli.session.BackgroundSession
import dev.propelmc.cli.session.NoServerException
import dev.propelmc.cli.session.RoundProblem
import dev.propelmc.cli.session.RunningSession
import dev.propelmc.cli.session.SessionLock
import dev.propelmc.cli.session.SessionOptions
import dev.propelmc.cli.session.SessionRecord
import dev.propelmc.cli.ui.TerminalUI
import java.io.File

/** Starts a [BackgroundSession] with the arguments of `propel dev`. The tests have another one. */
internal typealias StartInBackground =
    (projectDir: File, args: List<String>, show: (String) -> Unit) -> BackgroundSession.Start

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
   * the session ([SessionOptions]). [prepare] asks and checks what a new one needs.
   */
  fun run(args: List<String>, asked: Map<String, String>, prepare: () -> Unit) {
    while (true) {
      joined(asked)?.let {
        return tell(it, "'propel dev' runs here already")
      }
      prepare()
      started(args)?.let {
        return tell(it, "Goes on in the background")
      }
    }
  }

  private fun tell(session: SessionRecord, what: String) {
    if (printError != null) return ui.data(SessionState(session).toJson().toString())
    ui.block { success("$what. 'propel dev logs -f' shows it") }
    session.address?.let(ui::data)
  }

  /** The session that runs here, once it is ready. Null when there is none, or none any more. */
  private fun joined(asked: Map<String, String>): SessionRecord? {
    if (!SessionLock.isHeld(projectDir)) return null
    val session = RunningSession(projectDir)
    return try {
      spin("Waiting for the 'propel dev' that runs here...") {
        val missing = SessionOptions.missing(asked, session.now().options)
        if (missing.isNotEmpty()) throw notWith(missing)
        session.ready()
      }
    } catch (e: NoServerException) {
      if (e.isThere) throw commandFailed(e)
      null
    }
  }

  private fun notWith(missing: List<String>): CommandFailed {
    val hint =
        if (missing == listOf(SessionOptions.FRESH_WORLD))
            "'propel dev reload --fresh-world' starts its world over"
        else "End it first with 'propel dev stop', or do without"
    val problem = "'propel dev' runs here already, but not with ${missing.joinToString()}"
    return CommandFailed(PropelApiException.IN_USE, problem, listOf(hint))
  }

  /** Null when somebody else has started one meanwhile. */
  private fun started(args: List<String>): SessionRecord? {
    val inBackground = args.map { if (it == OPTION) IS_DETACHED else it }
    val said = mutableListOf<String>()
    val shown = Said()
    val start =
        spin("Starting the session...") {
          startInBackground(projectDir, inBackground) {
            if (printError == null) shown.show(it) else said += it
          }
        }
    if (start.session == null && start.exitCode != RUNS_ALREADY) throw ended(start, said)
    return start.session
  }

  private fun ended(start: BackgroundSession.Start, said: List<String>): Exception {
    // As by `propel dev stop`.
    if (start.exitCode == 0) return CommandFailed(CANCELLED, "It was ended before it was ready")
    if (printError != null) {
      val error = said.lastOrNull { it.startsWith("{") }
      // As where its Java does not even start.
      val silence = "The session has ended and does not say why"
      printError(error ?: return CommandFailed(INTERNAL, silence, lines = said))
    }
    return ProgramResult(start.exitCode) // It has said why.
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

    /** What it ends with when its first round has come to nothing. */
    fun failed(problem: RoundProblem): CommandFailed {
      val hint = "Nothing runs in the background now. Put that right and start it again"
      val details = JsonObject().apply { add("lines", jsonOf(problem.lines)) }
      return CommandFailed(problem.code, problem.message, listOf(hint), details = details)
    }
  }
}
