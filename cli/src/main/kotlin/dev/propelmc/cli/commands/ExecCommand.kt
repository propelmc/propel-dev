package dev.propelmc.cli.commands

import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import com.google.gson.JsonObject
import dev.propelmc.cli.propel.ExecRequest
import dev.propelmc.cli.propel.ExecResult
import dev.propelmc.cli.propel.PropelApiException
import dev.propelmc.cli.propel.PropelClient
import dev.propelmc.cli.propel.PropelEnvironment
import dev.propelmc.cli.session.NoServerException
import dev.propelmc.cli.session.RoundProblem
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
 * **Mirrors `propel box exec` (`src/cli.rs` and `src/commands/manage.rs` of
 * `propelmc/propel-box`)**: what it takes and its JSON are the same, but for `--allow-old`, as a
 * box has no build to wait for.
 */
internal class ExecCommand(
    ui: TerminalUI,
    environment: PropelEnvironment,
    private val connect: () -> PropelClient,
) : PropelCommand("exec", ui, environment) {
  override val answersInJson = true

  private val line by argument("COMMAND", help = "The console command, in quotes")
  private val expect by
      option("--expect", metavar = "REGEX", help = "Wait for a line that matches, or fail")
  private val timeout by
      durationOption("--timeout", "How long it may take (default: 30s)").default(DEFAULT_TIMEOUT_MS)
  private val allowOld by
      option(
              RunningServer.ALLOW_OLD,
              help =
                  "If the last save did not build, use the server that still runs the code before it",
          )
          .flag()
  private val projectDir = File(System.getProperty("user.dir"))

  override fun help(context: Context) =
      """
      Run a console command on the dev server

      It waits until the server has what was last saved, or fails and says why. Whether the
      command itself worked, only its output tells: with --expect that is checked.
      """
          .trimIndent()

  override fun act() {
    val server = RunningServer(projectDir, allowOld, connect = connect)
    val result =
        try {
          server.exec(request())
        } catch (e: NoServerException) {
          val (code, message, lines) = e.problem
          val shown = if (code == RoundProblem.BUILD_FAILED) CommandFailed.lastOf(lines) else lines
          val details = JsonObject().apply { add("lines", jsonOf(lines)) }
          throw CommandFailed(code, message, listOf(e.hint), shown, details).because(e)
        } catch (e: IOException) {
          e.rethrowInterrupt()
          noteOldCode(server.ranOn)
          throw failed(e, server.ranOn)
        }
    if (inJson) ui.data(describe(result, server.ranOn).toString())
    else {
      shown(result).forEach(ui::data)
      noteOldCode(server.ranOn)
    }
  }

  /** Whoever asked for [allowOld] hears when it made a difference, whatever came of the command. */
  private fun noteOldCode(ranOn: SessionRecord?) {
    val problem = ranOn?.problem ?: return
    if (inJson) return
    val age = RunningServer.ageOf(ranOn.codeFrom)
    ui.block { warning("${problem.message}, so this is from the code of $age") }
  }

  /** The same for a program, which hears either way. Nobody else ever gets old code. */
  private fun JsonObject.addOldCode(ranOn: SessionRecord?) {
    if (allowOld && ranOn != null) addProperty("old_code", ranOn.problem != null)
  }

  private fun request(): ExecRequest {
    // Propel would refuse the latter, but only once there is a server.
    if (line.isBlank() || line.any(Char::isISOControl)) {
      val problem = "The command is one line, not blank and without control characters"
      throw CommandFailed(PropelApiException.INVALID_ARGUMENT, problem)
    }
    return ExecRequest(line, expect, timeout)
  }

  private fun failed(e: IOException, ranOn: SessionRecord?): CommandFailed {
    val failure = commandFailed(e, ui.verbose)
    if (e !is PropelApiException) return failure
    val isMismatch = e.code == PropelApiException.EXPECT_NOT_MATCHED
    return CommandFailed(
        failure.code,
        if (isMismatch) "\"$line\" printed nothing that matches \"$expect\"" else failure.message,
        failure.hints,
        failure.lines,
        failure.details.apply { addOldCode(ranOn) },
        failure.isRetryable,
    )
  }

  /** With `--expect`, the line that was asked for is what a script wants. */
  private fun shown(result: ExecResult) =
      if (result.matched) result.lines.takeLast(1) else result.lines

  private fun describe(result: ExecResult, ranOn: SessionRecord?) =
      JsonObject().apply {
        addProperty("line", line)
        addProperty("expect", expect)
        addProperty("matched", result.lines.lastOrNull().takeIf { result.matched })
        add("lines", jsonOf(result.lines))
        addOldCode(ranOn)
      }

  private companion object {
    const val DEFAULT_TIMEOUT_MS = 30_000L
  }
}
