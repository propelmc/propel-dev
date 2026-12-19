package dev.propelmc.cli.commands

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import dev.propelmc.cli.config.HumanDuration
import dev.propelmc.cli.propel.ExecRequest
import dev.propelmc.cli.propel.ExecResult
import dev.propelmc.cli.propel.InvalidPropelHostException
import dev.propelmc.cli.propel.PropelApiException
import dev.propelmc.cli.propel.PropelClient
import dev.propelmc.cli.propel.PropelConnection
import dev.propelmc.cli.propel.PropelEnvironment
import dev.propelmc.cli.propel.PropelProtocolException
import dev.propelmc.cli.propel.PropelTooOldException
import dev.propelmc.cli.propel.PropelUnreachableException
import dev.propelmc.cli.session.NoServerException
import dev.propelmc.cli.session.RunningServer
import dev.propelmc.cli.ui.TerminalUI
import dev.propelmc.cli.util.rethrowInterrupt
import java.io.File
import java.io.IOException

/**
 * `propel dev exec`: a console command for the server of the session that runs in this project,
 * from another terminal, a script or an agent. It waits for a build or a reload that is under way.
 *
 * **Mirrors `propel box exec` (`src/cli.rs`, `src/commands/manage.rs` and `src/error.rs` of
 * `propelmc/propel-box`)**: what it takes, its JSON and the exit codes are the same.
 */
internal class ExecCommand(
    private val ui: TerminalUI,
    private val environment: Map<String, String> = System.getenv(),
    private val connect: () -> PropelClient = PropelConnection()::open,
) : CliktCommand(name = "exec") {
  private val line by argument("COMMAND", help = "The console command, in quotes")
  private val expect by
      option("--expect", metavar = "REGEX", help = "Wait for a line that matches, or fail")
  private val timeout by
      option("--timeout", metavar = "DURATION", help = "How long it may take (default: 30s)")
  private val json by option(JSON, help = "Answer in JSON").flag()
  private val projectDir = File(System.getProperty("user.dir"))

  override fun help(context: Context) = "Run a console command on the running dev server"

  override fun run() {
    val asJson = json || isJsonWanted()
    val problem =
        try {
          val result = RunningServer(projectDir, connect).exec(request())
          if (asJson) ui.data(describe(result).toString()) else shown(result).forEach(ui::data)
          return
        } catch (e: InvalidArgument) {
          Problem(PropelApiException.INVALID_ARGUMENT, Failure(e.message.orEmpty()))
        } catch (e: NoServerException) {
          Problem(codeOf(e.reason), Failure(e.reason.message, listOf(e.reason.hint)))
        } catch (e: IOException) {
          e.rethrowInterrupt()
          problemOf(e)
        }
    end(problem, asJson)
  }

  /**
   * Ends the command for [args] that it does not take, for which [message] says why. They never get
   * as far as [run].
   */
  fun refuse(message: String, args: List<String>): Nothing =
      end(
          Problem(
              PropelApiException.INVALID_ARGUMENT,
              Failure(message, listOf("'propel dev exec --help' says what it takes")),
          ),
          asJson = JSON in args || isJsonWanted(),
      )

  private fun isJsonWanted() = PropelEnvironment(environment::get).json

  private class InvalidArgument(message: String) : Exception(message)

  private fun request(): ExecRequest {
    // Propel would refuse the latter, but only once there is a server.
    if (line.isBlank() || line.any(Char::isISOControl)) {
      throw InvalidArgument("The command is one line, not blank and without control characters")
    }
    val timeoutMs = timeout?.let(::durationOf) ?: DEFAULT_TIMEOUT_MS
    return ExecRequest(line, expect, timeoutMs)
  }

  /** As in Propel Box, a bare number is seconds. */
  private fun durationOf(text: String): Long {
    val written = text.trim()
    val isNumber = written.isNotEmpty() && written.all { it in '0'..'9' }
    return HumanDuration.parse(if (isNumber) "${written}s" else written)?.millis
        ?: throw InvalidArgument("--timeout \"$text\" is no duration, like 30s, 2m or 500ms")
  }

  /** Why it came to nothing. [cause] is Propel's own answer. */
  private class Problem(
      val code: String,
      val failure: Failure,
      val isRetryable: Boolean = false,
      val cause: PropelApiException? = null,
  )

  private fun codeOf(reason: NoServerException.Reason) =
      when (reason) {
        NoServerException.Reason.NO_SESSION,
        NoServerException.Reason.SILENT_SESSION -> PropelApiException.NOT_FOUND
        NoServerException.Reason.CRASHED -> PropelApiException.GUEST_CRASHED
        NoServerException.Reason.NO_SERVER -> PLUGIN_FAILED
      }

  private fun problemOf(e: IOException): Problem {
    val failure = failureOf(e)
    return when (e) {
      is PropelApiException -> {
        val isMismatch = e.code == PropelApiException.EXPECT_NOT_MATCHED
        val said = "\"$line\" printed nothing that matches \"$expect\""
        Problem(e.code, if (isMismatch) Failure(said) else failure, e.retryable, e)
      }
      is PropelUnreachableException ->
          Problem(PropelApiException.DAEMON_UNREACHABLE, failure, isRetryable = true)
      is PropelProtocolException,
      is PropelTooOldException -> Problem(PropelApiException.VERSION_MISMATCH, failure)
      is InvalidPropelHostException -> Problem(PropelApiException.INVALID_ARGUMENT, failure)
      else -> Problem(INTERNAL, failure)
    }
  }

  /** With `--expect`, the line that was asked for is what a script wants. */
  private fun shown(result: ExecResult) =
      if (result.matched) result.lines.takeLast(1) else result.lines

  private fun describe(result: ExecResult) =
      JsonObject().apply {
        addProperty("line", line)
        addProperty("expect", expect)
        addProperty("matched", result.lines.lastOrNull().takeIf { result.matched })
        add("lines", JsonArray().apply { result.lines.forEach(::add) })
      }

  private fun end(problem: Problem, asJson: Boolean): Nothing {
    if (asJson) echo(describe(problem), err = true)
    else {
      ui.block {
        error(problem.failure.headline)
        problem.cause?.output.orEmpty().takeLast(OUTPUT_LINES).forEach(::status)
        problem.failure.hints.forEach(::status)
      }
      ui.endView()
    }
    throw ProgramResult(exitCodeOf(problem.code))
  }

  private fun describe(problem: Problem): JsonObject {
    val error =
        JsonObject().apply {
          addProperty("code", problem.code)
          addProperty("message", problem.failure.headline)
          addProperty("retryable", problem.isRetryable)
          problem.cause?.details?.let { add("details", it) }
          problem.failure.hints.firstOrNull()?.let { addProperty("hint", it) }
        }
    return JsonObject().apply { add("error", error) }
  }

  internal companion object {
    private const val JSON = "--json"
    private const val DEFAULT_TIMEOUT_MS = 30_000L

    /** How much to show of what came instead of the line that was waited for. */
    private const val OUTPUT_LINES = 15

    // Codes that are Propel Box's, not Propel's.
    private const val PLUGIN_FAILED = "plugin_failed"
    private const val INTERNAL = "internal"

    private const val EXIT_INTERNAL = 1
    private const val EXIT_EXPECT = 10
    private const val EXIT_SERVER = 11
    private const val EXIT_PLUGIN = 12
    private const val EXIT_RUNTIME = 13
    private const val EXIT_ARGUMENT = 14

    /**
     * Those of Propel Box (its README and `src/error.rs`), by Propel's error codes. Not among them
     * are the codes that only a build or a start ends with, which are never asked for here.
     */
    fun exitCodeOf(code: String): Int =
        when (code) {
          PropelApiException.EXPECT_NOT_MATCHED,
          PropelApiException.TIMEOUT -> EXIT_EXPECT
          PropelApiException.GUEST_CRASHED -> EXIT_SERVER
          PLUGIN_FAILED -> EXIT_PLUGIN
          PropelApiException.DAEMON_UNREACHABLE,
          PropelApiException.UNAUTHORIZED,
          PropelApiException.VERSION_MISMATCH,
          PropelApiException.CAPACITY_EXHAUSTED,
          PropelApiException.ENV_UNSUPPORTED,
          PropelApiException.NOT_IMPLEMENTED,
          PropelApiException.KVM_ENTRY_FAILED,
          PropelApiException.IN_USE -> EXIT_RUNTIME
          PropelApiException.INVALID_ARGUMENT,
          PropelApiException.NOT_FOUND -> EXIT_ARGUMENT
          else -> EXIT_INTERNAL
        }
  }
}
