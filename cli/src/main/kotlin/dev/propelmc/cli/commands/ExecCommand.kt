package dev.propelmc.cli.commands

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import com.google.gson.GsonBuilder
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import dev.propelmc.cli.config.HumanDuration
import dev.propelmc.cli.propel.ExecRequest
import dev.propelmc.cli.propel.ExecResult
import dev.propelmc.cli.propel.PropelApiException
import dev.propelmc.cli.propel.PropelClient
import dev.propelmc.cli.propel.PropelConnection
import dev.propelmc.cli.propel.PropelEnvironment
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
 * **Mirrors `propel box exec` (`src/commands/manage.rs` and `src/error.rs` of
 * `propelmc/propel-box`)**: the options, the JSON and the exit codes are the same.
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
  private val json by option("--json", help = "Answer in JSON").flag()
  private val projectDir = File(System.getProperty("user.dir"))

  override fun help(context: Context) = "Run a console command on the running dev server"

  override fun run() {
    val asJson = json || PropelEnvironment(environment::get).json
    try {
      val timeoutMs = timeout?.let { durationOf(it) ?: end(noDuration(it), asJson) }
      val request = ExecRequest(line, expect, timeoutMs ?: DEFAULT_TIMEOUT_MS)
      val result = RunningServer(projectDir, connect).exec(request)
      if (asJson) ui.data(gson.toJson(describe(request, result)))
      else shown(result).forEach(ui::data)
    } catch (e: NoServerException) {
      end(Problem(codeOf(e), e.message.orEmpty(), hints = listOf(e.hint)), asJson)
    } catch (e: IOException) {
      e.rethrowInterrupt()
      end(problemOf(e), asJson)
    }
  }

  /** As in Propel Box, a bare number is seconds. */
  private fun durationOf(text: String): Long? {
    val written = if (text.isNotEmpty() && text.all(Char::isDigit)) "${text}s" else text
    return HumanDuration.parse(written)?.millis?.takeIf { it > 0 }
  }

  private fun noDuration(text: String) =
      Problem(
          PropelApiException.INVALID_ARGUMENT,
          "--timeout \"$text\" is no duration, like 30s, 2m or 500ms",
      )

  /** Why it came to nothing. [details] are Propel's own. */
  private class Problem(
      val code: String,
      val message: String,
      val hints: List<String> = emptyList(),
      val output: List<String> = emptyList(),
      val retryable: Boolean = false,
      val details: JsonObject? = null,
  )

  private fun codeOf(e: NoServerException) =
      when (e.reason) {
        NoServerException.Reason.NO_SESSION -> PropelApiException.NOT_FOUND
        NoServerException.Reason.SESSION_ENDED,
        NoServerException.Reason.NO_SERVER -> PLUGIN_FAILED
      }

  private fun problemOf(e: IOException): Problem {
    val failure = failureOf(e)
    if (e !is PropelApiException) {
      val code =
          if (e is PropelUnreachableException) PropelApiException.DAEMON_UNREACHABLE
          else PropelApiException.VERSION_MISMATCH
      return Problem(code, failure.headline, failure.hints)
    }
    val message =
        if (e.code != PropelApiException.EXPECT_NOT_MATCHED) failure.headline
        else "\"$line\" printed nothing that matches \"$expect\""
    return Problem(e.code, message, failure.hints, e.output, e.retryable, e.details)
  }

  /** With `--expect`, the line that was asked for is what a script wants. */
  private fun shown(result: ExecResult) =
      if (result.matched) result.lines.takeLast(1) else result.lines

  private fun describe(request: ExecRequest, result: ExecResult) =
      JsonObject().apply {
        addProperty("line", request.line)
        addProperty("expect", request.expect)
        addProperty("matched", result.lines.lastOrNull().takeIf { result.matched })
        add("lines", arrayOf(result.lines))
      }

  private fun arrayOf(lines: List<String>): JsonElement = gson.toJsonTree(lines)

  private fun end(problem: Problem, asJson: Boolean): Nothing {
    if (asJson) {
      val error =
          JsonObject().apply {
            addProperty("code", problem.code)
            addProperty("message", problem.message)
            addProperty("retryable", problem.retryable)
            problem.details?.let { add("details", it) }
            problem.hints.firstOrNull()?.let { addProperty("hint", it) }
          }
      val answer = JsonObject().apply { add("error", error) }
      echo(errors.toJson(answer), err = true)
    } else {
      ui.block {
        error(problem.message)
        problem.output.takeLast(OUTPUT_LINES).forEach(::status)
        problem.hints.forEach(::status)
      }
      ui.endView()
    }
    throw ProgramResult(exitCodeOf(problem.code))
  }

  internal companion object {
    private const val DEFAULT_TIMEOUT_MS = 30_000L

    /** How much to show of what came instead of the line that was waited for. */
    private const val OUTPUT_LINES = 20

    /** Propel Box's own code. */
    private const val PLUGIN_FAILED = "plugin_failed"

    private const val EXIT_EXPECT = 10
    private const val EXIT_SERVER = 11
    private const val EXIT_PLUGIN = 12
    private const val EXIT_RUNTIME = 13
    private const val EXIT_ARGUMENT = 14

    private val gson = GsonBuilder().serializeNulls().disableHtmlEscaping().create()
    private val errors = GsonBuilder().disableHtmlEscaping().create()

    /** Those of Propel Box (its README and `src/error.rs`), by Propel's error codes. */
    fun exitCodeOf(code: String): Int =
        when (code) {
          PropelApiException.EXPECT_NOT_MATCHED,
          PropelApiException.TIMEOUT -> EXIT_EXPECT
          "guest_crashed" -> EXIT_SERVER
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
          else -> 1
        }
  }
}
