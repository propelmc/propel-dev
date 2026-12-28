package dev.propelmc.cli.session

import dev.propelmc.cli.gradle.ProjectMetadata
import dev.propelmc.cli.instant.CompanionLink
import dev.propelmc.cli.instant.RedefineCapability
import dev.propelmc.cli.ipc.CompanionClient
import dev.propelmc.cli.ipc.InstantSwapRequest
import dev.propelmc.cli.ipc.InstantWaitResult
import dev.propelmc.cli.propel.HostAddress
import dev.propelmc.cli.propel.LogStream
import dev.propelmc.cli.propel.PropelClient
import dev.propelmc.cli.server.BaseSnapshot
import dev.propelmc.cli.ui.TerminalUI
import dev.propelmc.cli.ui.formatServerLine
import dev.propelmc.cli.ui.isAboutTheCompanion

/**
 * A running server and the session's connections to it. One ends with each structural reload, and
 * the next one takes its place.
 */
internal class DevServer(
    val id: String,
    /** Where Propel forwards the game port. */
    val game: HostAddress,
    val log: ServerLog,
    /** Null on a server that the companion does not run on. */
    companion: CompanionClient?,
) : AutoCloseable {
  var companion: CompanionClient? = companion
    private set

  /**
   * What this server is for, once its plugin runs on it. Null until then: what a server holds whose
   * deploy failed must never replace the state that it was given.
   */
  var plan: Plan? = null

  /** The state of a server that this session did not start, but has taken over. */
  var leftState: DevState? = null

  /** The state that this server got, if what it holds may take the place of that. */
  val state: DevState?
    get() = plan?.state ?: leftState

  /** What it was restored from. Null until it has been made the session's. */
  var base: BaseSnapshot? = null

  /** The ports that it listens on for nobody but itself, once the plugin was loaded. */
  var loopbackPorts: List<Int> = emptyList()

  /** The plugins on it that have data which the next server does not get. */
  var unkept: List<String> = emptyList()

  /** Whether next to nothing is left of its memory. Then it can be too slow for anything. */
  var isShortOfMemory = false

  /** Saving the state stops the plugin, so that it writes what it has in memory. */
  var isPluginStopped = false

  /** Once it has been served. Without a companion it came with the plugin, and gets no state. */
  val isPluginRunning: Boolean
    get() = (state != null || companion == null) && !isPluginStopped

  /** For what can do without a companion. */
  val link: CompanionLink
    get() = companion ?: NoCompanion

  /** False once a connection has ended, as each does with the server. It may have other reasons. */
  val seemsUp: Boolean
    get() = log.isRunning && companion?.isConnected != false

  fun reconnected(companion: CompanionClient) {
    this.companion?.close()
    this.companion = companion
  }

  /** Lets go of the server, which goes on running. */
  override fun close() {
    companion?.close()
    log.close()
  }

  private object NoCompanion : CompanionLink {
    override val isConnected = false
    override val capability = RedefineCapability.NONE

    override fun sendStatus(state: String, duration: String?, message: String?) = false

    override fun sendInstantSwap(request: InstantSwapRequest) = false

    override fun awaitInstantReport(expectedRequestId: String, timeoutMs: Long) =
        InstantWaitResult.ServerExited
  }
}

/**
 * Shows a server's log in the terminal, from its restore on, or from the offset [from]. From the
 * beginning if [plugin] was already there: as [StartLog] does it up to [startEnd], and then all of
 * it.
 */
internal class ServerLog(
    /** The one to ask now: a session connects to Propel again when it has to. */
    private val client: () -> PropelClient,
    private val id: String,
    private val ui: TerminalUI,
    plugin: ProjectMetadata? = null,
    startEnd: Long = 0,
    from: Long? = null,
) : AutoCloseable {
  private val running = RunningLog(::print)
  private val start = plugin?.let { StartLog(it, startEnd, ::show) }
  @Volatile private var next: Long? = if (start == null) from else 0
  private var stream: LogStream = open()

  val isRunning: Boolean
    get() = stream.isRunning

  /** Goes on where a lost connection left off. */
  fun reopen() {
    stream.close()
    stream = open()
  }

  private fun open(): LogStream =
      client().streamLogs(id, from = next) { line ->
        next = line.next
        start?.add(line) ?: show(line.text)
      }

  private fun show(line: String) = if (ui.verbose) print(line) else running.add(line)

  private fun print(line: String) {
    if (!isAboutTheCompanion(line)) ui.serverLog(formatServerLine(line))
  }

  /** Whether the plugin that was there from the beginning runs, as far as anybody can tell. */
  fun pluginRuns(runs: Boolean) {
    start?.pluginRuns(runs)
  }

  override fun close() {
    stream.close()
    start?.close()
    running.close()
  }
}
