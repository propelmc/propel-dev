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
import dev.propelmc.cli.propel.PropelApiException
import dev.propelmc.cli.propel.PropelClient
import dev.propelmc.cli.propel.PropelConnection
import dev.propelmc.cli.propel.PropelEnvironment
import dev.propelmc.cli.propel.PropelUnreachableException
import dev.propelmc.cli.session.NoServerException
import dev.propelmc.cli.session.RunningServer
import dev.propelmc.cli.session.SessionRecord
import dev.propelmc.cli.ui.TerminalUI
import dev.propelmc.cli.util.rethrowInterrupt
import java.io.File
import java.io.IOException

/**
 * `propel dev exec`: a console command for the server of the session that runs in this project,
 * from another terminal, a script or an agent. The command meets the plugin as it was last saved,
 * or fails with the reason why that is not possible.
 *
 * **Mirrors `propel box exec` (`src/cli.rs`, `src/commands/manage.rs` and `src/error.rs` of
 * `propelmc/propel-box`)**: what it takes, its JSON and the exit codes are the same, but for
 * `--allow-old`, as a box has no build to wait for.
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
  private val allowOld by
      option(
              RunningServer.ALLOW_OLD,
              help =
                  "If the last save did not build, use the server that still runs the code before it",
          )
          .flag()
  private val json by option(JSON, help = "Answer in JSON").flag()
  private val projectDir = File(System.getProperty("user.dir"))

  override fun help(context: Context) =
      "Run a console command on the dev server, once it has what was last saved"

  override fun run() {
    val asJson = json || isJsonWanted()
    val server = RunningServer(projectDir, allowOld, connect = connect)
    val problem =
        try {
          val result = server.exec(request())
          if (asJson) ui.data(describe(result, server.ranOn).toString())
          else {
            shown(result).forEach(ui::data)
            noteOldCode(server.ranOn)
          }
          return
        } catch (e: InvalidArgument) {
          Problem(PropelApiException.INVALID_ARGUMENT, Failure(e.message.orEmpty()))
        } catch (e: NoServerException) {
          val lines = e.problem.lines
          val details = JsonObject().apply { add("lines", arrayOf(lines)) }
          Problem(e.problem.code, Failure(e.problem.message, listOf(e.hint)), lines, details)
        } catch (e: IOException) {
          e.rethrowInterrupt()
          problemOf(e, server.ranOn).also { if (!asJson) noteOldCode(server.ranOn) }
        }
    end(problem, asJson)
  }

  /** Whoever asked for [allowOld] hears when it made a difference, whatever came of the command. */
  private fun noteOldCode(ranOn: SessionRecord?) {
    val problem = ranOn?.problem ?: return
    val age = RunningServer.ageOf(ranOn.codeFrom)
    echo("${problem.message}, so this is from the code of $age", err = true)
  }

  /** The same for a program, which hears either way. Nobody else ever gets old code. */
  private fun JsonObject.addOldCode(ranOn: SessionRecord?) {
    if (allowOld && ranOn != null) addProperty("old_code", ranOn.problem != null)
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

  /** Why it came to nothing. The user sees [lines] below it, and a program [details]. */
  private class Problem(
      val code: String,
      val failure: Failure,
      val lines: List<String> = emptyList(),
      val details: JsonObject? = null,
      val isRetryable: Boolean = false,
  )

  private fun problemOf(e: IOException, ranOn: SessionRecord?): Problem {
    val code = errorCodeOf(e)
    if (e !is PropelApiException) {
      return Problem(code, failureOf(e), isRetryable = e is PropelUnreachableException)
    }
    val isMismatch = code == PropelApiException.EXPECT_NOT_MATCHED
    val said = "\"$line\" printed nothing that matches \"$expect\""
    val failure = if (isMismatch) Failure(said) else failureOf(e)
    val details = e.details ?: JsonObject()
    details.addOldCode(ranOn)
    return Problem(code, failure, e.output, details.takeUnless { it.isEmpty }, e.retryable)
  }

  private fun arrayOf(lines: List<String>) = JsonArray().apply { lines.forEach(::add) }

  /** With `--expect`, the line that was asked for is what a script wants. */
  private fun shown(result: ExecResult) =
      if (result.matched) result.lines.takeLast(1) else result.lines

  private fun describe(result: ExecResult, ranOn: SessionRecord?) =
      JsonObject().apply {
        addProperty("line", line)
        addProperty("expect", expect)
        addProperty("matched", result.lines.lastOrNull().takeIf { result.matched })
        add("lines", arrayOf(result.lines))
        addOldCode(ranOn)
      }

  private fun end(problem: Problem, asJson: Boolean): Nothing {
    if (asJson) echo(describe(problem), err = true)
    else {
      ui.block {
        error(problem.failure.headline)
        problem.lines.takeLast(OUTPUT_LINES).forEach(::status)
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
          problem.details?.let { add("details", it) }
          problem.failure.hints.firstOrNull()?.let { addProperty("hint", it) }
        }
    return JsonObject().apply { add("error", error) }
  }

  internal companion object {
    private const val JSON = "--json"
    private const val DEFAULT_TIMEOUT_MS = 30_000L

    /** How much to show of what the server or the build has said. */
    private const val OUTPUT_LINES = 15

    private const val EXIT_INTERNAL = 1
    private const val EXIT_EXPECT = 10
    private const val EXIT_SERVER = 11
    private const val EXIT_PLUGIN = 12
    private const val EXIT_RUNTIME = 13
    private const val EXIT_ARGUMENT = 14

    private val EXIT_CODES =
        mapOf(
            EXIT_EXPECT to listOf("expect_not_matched", "timeout"),
            EXIT_SERVER to
                listOf(
                    "boot_failed",
                    "restore_failed",
                    "guest_crashed",
                    "step_failed",
                    "snapshot_stale",
                    "unsupported_snapshot",
                    "flush_failed",
                    "download_failed",
                    "remote_fetch_failed",
                    "remote_store_failed",
                    "server_busy",
                ),
            EXIT_PLUGIN to listOf("build_failed", "plugin_failed", "plugin_load_failed"),
            EXIT_RUNTIME to
                listOf(
                    "daemon_unreachable",
                    "unauthorized",
                    "version_mismatch",
                    "capacity_exhausted",
                    "env_unsupported",
                    "not_implemented",
                    "infra_kvm_entry_failed",
                    "in_use",
                ),
            EXIT_ARGUMENT to
                listOf(
                    "invalid_argument",
                    "recipe_invalid",
                    "not_found",
                    "name_conflict",
                    "durable_ineligible",
                ),
        )

    /**
     * Those of Propel Box (its README and `src/error.rs`), by Propel's error codes. What the
     * session's last round failed with is among them, so all that a server is built or started
     * with.
     */
    fun exitCodeOf(code: String): Int =
        EXIT_CODES.entries.firstOrNull { code in it.value }?.key ?: EXIT_INTERNAL
  }
}
