package dev.propelmc.cli.commands

import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.int
import com.github.ajalt.clikt.parameters.types.restrictTo
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import dev.propelmc.cli.propel.PropelApiException
import dev.propelmc.cli.propel.PropelEnvironment
import dev.propelmc.cli.session.NoServerException
import dev.propelmc.cli.session.RoundProblem
import dev.propelmc.cli.session.RunningSession
import dev.propelmc.cli.session.SessionLock
import dev.propelmc.cli.session.SessionLog
import dev.propelmc.cli.session.SessionRecord
import dev.propelmc.cli.session.SessionRequest
import dev.propelmc.cli.ui.TerminalUI
import dev.propelmc.cli.util.TimeLimit
import java.io.File
import kotlin.system.exitProcess
import sun.misc.Signal

/** A command for the session that runs in this project, in a terminal or in the background. */
internal abstract class SessionCommand(
    name: String,
    ui: TerminalUI,
    environment: PropelEnvironment,
) : PropelCommand(name, ui, environment) {
  final override val answersInJson = true
  protected val projectDir = File(System.getProperty("user.dir"))
  protected val session = RunningSession(projectDir)

  /** Does what the session is needed for, or says why that is not possible. */
  protected fun <T> withSession(work: RunningSession.() -> T): T =
      try {
        session.work()
      } catch (e: NoServerException) {
        throw commandFailed(e)
      }

  protected fun tell(state: SessionState) {
    if (inJson) ui.data(state.toJson().toString()) else state.lines().forEach(ui::data)
  }
}

/** `propel dev status`. */
internal class StatusCommand(ui: TerminalUI, environment: PropelEnvironment) :
    SessionCommand("status", ui, environment) {
  private val wait by
      option(
              "--wait",
              help = "Wait until the server has what was last saved, or fail and say why not",
          )
          .flag()
  private val timeout by
      durationOption("--timeout", "How long to --wait, which it includes (default: no limit)")

  override fun help(context: Context) = "Show whether the session is ready, and where to join"

  override fun act() {
    val limit = TimeLimit(timeout)
    val waits = wait || timeout != null
    tell(SessionState(withSession { if (waits) ready(limit) else now() }))
  }
}

/** `propel dev reload`: what the keys do. */
internal class ReloadCommand(ui: TerminalUI, environment: PropelEnvironment) :
    SessionCommand("reload", ui, environment) {
  private val freshData by
      option("--fresh-data", help = "Give the plugins that start with yours new data").flag()
  private val freshWorld by
      option(
              "--fresh-world",
              help =
                  "Delete the dev world and all else that the server has kept, also with --fresh-data",
          )
          .flag()
  private val timeout by durationOption("--timeout", "How long to wait for it (default: no limit)")

  override fun help(context: Context) = "Build and take a fresh server, whatever has changed"

  override fun act() {
    val request =
        when {
          freshWorld -> SessionRequest.FRESH_WORLD
          freshData -> SessionRequest.FRESH_DATA
          else -> SessionRequest.RELOAD
        }
    tell(SessionState(withSession { reload(request, TimeLimit(timeout)) }))
  }
}

/** `propel dev stop`: what Ctrl-C does. */
internal class StopCommand(ui: TerminalUI, environment: PropelEnvironment) :
    SessionCommand("stop", ui, environment) {
  override fun help(context: Context) = "Save the world, stop the server and end the session"

  /** Nothing runs afterwards, which is what was asked for. So that nothing ran is no failure. */
  override fun act() {
    val end = withSession { stop() }
    end.lostWorld?.let { throw CommandFailed(it.code, it.message, hints = it.lines) }
    when {
      inJson -> ui.data(JsonObject().apply { addProperty("stopped", end.isNew) }.toString())
      end.isNew -> ui.block { success("The session has ended, and its world is saved") }
      else -> ui.status("No 'propel dev' is running in this project")
    }
  }
}

/** `propel dev logs`. **Mirrors `propel box logs`** in its options. */
internal class LogsCommand(ui: TerminalUI, environment: PropelEnvironment) :
    SessionCommand("logs", ui, environment) {
  private val follow by
      option("-f", "--follow", help = "Go on with new lines until the session ends").flag()
  private val tail by
      option("--tail", metavar = "N", help = "Only the last N lines").int().restrictTo(min = 0)

  override fun help(context: Context) =
      "Print what the session has said, with the log of its servers"

  override fun act() {
    if (inJson && follow) {
      val problem = "--json prints the log once: it can't --follow"
      throw CommandFailed(PropelApiException.INVALID_ARGUMENT, problem)
    }
    SessionLog.Reader(projectDir).use { log ->
      if (!log.isThere) {
        val problem = "No 'propel dev' has run in this project"
        val hint = "Start one with 'propel dev'"
        throw CommandFailed(PropelApiException.NOT_FOUND, problem, listOf(hint))
      }
      val lines = log.next().let { all -> tail?.let(all::takeLast) ?: all }
      if (inJson) {
        ui.data(JsonObject().apply { add("lines", jsonOf(lines)) }.toString())
        return
      }
      lines.forEach(ui::data)
      if (follow) follow(log)
      else if (!SessionLock.isHeld(projectDir)) ui.hint("That session has ended")
    }
  }

  private fun follow(log: SessionLog.Reader) {
    // It is how to end this, and so no failure.
    Signal.handle(Signal("INT")) { exitProcess(0) }
    while (SessionLock.isHeld(projectDir) && ui.isDataRead) {
      log.next().forEach(ui::data)
      Thread.sleep(LOOK_MS)
    }
    // Once it holds nothing any more, the program still says how it ended.
    Thread.sleep(LAST_WORDS_MS)
    log.next().forEach(ui::data)
  }

  private companion object {
    const val LOOK_MS = 100L
    const val LAST_WORDS_MS = 300L
  }
}

/** What there is to say of a [session], in words and for programs. */
internal class SessionState(
    private val session: SessionRecord,
    /** Whether this very command has started it. Null for one that starts none. */
    private val isNew: Boolean? = null,
) {
  private val trouble: RoundProblem? = session.trouble.takeUnless { session.working }
  private val state = if (session.working) "working" else if (trouble == null) "ready" else "failed"

  fun lines(): List<String> =
      when {
        session.working ->
            listOf("Working: the server does not have what was last saved yet") +
                session.doing?.let { listOf("  $it") }.orEmpty()
        trouble == null ->
            listOfNotNull(
                "Ready: the server has the code from ${session.ageOfCode()}",
                session.whatIsNew(),
                session.kept?.let { "The $it was kept, as nobody waited any more" },
            )
        else ->
            listOf("Not ready: ${trouble.message}") +
                CommandFailed.lastOf(trouble.lines).map { "  $it" } +
                session.whatIsLeft()
      } +
          listOfNotNull(session.address?.let { "Join: $it" }) +
          session.ports.orEmpty().map { "Port ${it.number}: ${it.address}" }

  fun toJson() =
      JsonObject().apply {
        addProperty("state", state)
        session.doing?.let { addProperty("doing", it) }
        session.server?.let { addProperty("server", it) }
        session.address?.let { addProperty("address", it) }
        session.ports?.let { add("ports", portsOf(it)) }
        session.codeFrom?.let { addProperty("code_from", it) }
        trouble?.let { add("problem", jsonOf(it)) }
        session.kept?.let { addProperty("kept", it) }
        session.startedOver?.let { addProperty("started_over", it) }
        session.startedOverPlugins?.let { add("started_over_plugins", jsonOf(it)) }
        session.pid?.let { addProperty("pid", it) }
        isNew?.let { addProperty(STARTED, it) }
      }

  private fun portsOf(ports: List<SessionRecord.Port>) =
      JsonArray().apply {
        for (port in ports) {
          add(
              JsonObject().apply {
                addProperty("number", port.number)
                addProperty("address", port.address)
              }
          )
        }
      }

  private fun jsonOf(problem: RoundProblem) =
      JsonObject().apply {
        addProperty("code", problem.code)
        addProperty("message", problem.message)
        add("lines", jsonOf(problem.lines))
      }

  companion object {
    const val STARTED = "started"
  }
}

/** For a command that is for a session, or for the server of one. [isNew] as in [SessionState]. */
internal fun commandFailed(e: NoServerException, isNew: Boolean? = null): CommandFailed {
  val (code, message, lines) = e.problem
  val shown = if (code == RoundProblem.BUILD_FAILED) CommandFailed.lastOf(lines) else lines
  val details =
      e.session?.let { SessionState(it, isNew).toJson() }
          ?: JsonObject().apply {
            add("lines", jsonOf(lines))
            isNew?.let { addProperty(SessionState.STARTED, it) }
          }
  return CommandFailed(code, message, listOf(e.hint), shown, details).because(e)
}
