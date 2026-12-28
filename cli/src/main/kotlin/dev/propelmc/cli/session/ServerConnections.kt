package dev.propelmc.cli.session

import dev.propelmc.cli.config.PropelTomlRules
import dev.propelmc.cli.config.RecipeSynthesizer
import dev.propelmc.cli.gradle.ProjectMetadata
import dev.propelmc.cli.ipc.CompanionClient
import dev.propelmc.cli.ipc.CompanionClient.ConnectOutcome
import dev.propelmc.cli.ipc.CompanionEndpoint
import dev.propelmc.cli.propel.Instance
import dev.propelmc.cli.propel.LogLine
import dev.propelmc.cli.propel.PropelClient
import dev.propelmc.cli.propel.PropelUnreachableException
import dev.propelmc.cli.server.BaseSnapshot
import dev.propelmc.cli.ui.TerminalUI
import dev.propelmc.cli.util.rethrowInterrupt
import java.io.IOException
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean

/** A server that Propel started, but that the session cannot use. The message is for the user. */
internal class ServerStartException(message: String) : IOException(message)

/**
 * Makes a [DevServer] of a server that runs: connects to its log and its companion, and leads the
 * session's [ports] to it. And connects again where that was lost.
 */
internal class ServerConnections(
    private val ui: TerminalUI,
    private val limits: SessionLimits,
    private val ports: ServerPorts,
    /** The one that the session's servers let in. */
    private val token: String,
    /** The one to ask now: a session connects to Propel again when it has to. */
    private val client: () -> PropelClient,
) {
  /** For [plan], just restored from [base]. */
  fun attach(instance: Instance, base: BaseSnapshot, plan: Plan): DevServer {
    if (!plan.isNative) return attach(instance, plan.hasCompanion)
    // The plugin was already there when the snapshot was taken, so it has said something.
    val end = base.snapshot.stats.snapshotLogOffset.takeUnless { ui.verbose } ?: 0
    return attach(instance, plan.hasCompanion, plan.metadata, end)
  }

  /**
   * The server that Propel answers with as [instance], once its companion has answered, too. Where
   * [plugin] was there from its first start on, its log is shown from there, and otherwise from
   * [logFrom] on: as of a [ServerLog].
   */
  fun attach(
      instance: Instance,
      withCompanion: Boolean,
      plugin: ProjectMetadata? = null,
      startEnd: Long = 0,
      logFrom: Long? = null,
  ): DevServer {
    ports.check(instance)
    val game =
        instance.forwarded(PropelTomlRules.GAME_PORT)
            ?: throw ServerStartException("Propel does not forward the game port")
    val log = ServerLog(client, instance.id, ui, plugin, startEnd, logFrom)
    var attached = false
    try {
      val companion = if (withCompanion) connectTo(instance, log) else null
      if (companion == null) log.pluginRuns(true)
      attached = true
      ports.leadTo(instance, game, withCompanion)
      return DevServer(instance.id, game, log, companion)
    } finally {
      if (!attached) log.close()
    }
  }

  /** The same for one that another session was connected to, which has shown its log until now. */
  fun attachAgain(instance: Instance): DevServer {
    val logFrom = linesOf(instance.id, from = null).lastOrNull()?.next
    return attach(instance, withCompanion = true, logFrom = logFrom)
  }

  /**
   * All that the server [id] has logged from its first start on, so also before its snapshot was
   * taken. Nothing where Propel does not tell: it is only asked for to explain something.
   */
  fun logOf(id: String): List<String> = linesOf(id, from = 0).map { it.text }

  /** [from] as of a [ServerLog]. */
  private fun linesOf(id: String, from: Long?): List<LogLine> {
    val lines = Collections.synchronizedList(mutableListOf<LogLine>())
    try {
      client().streamLogs(id, follow = false, from) { lines += it }.use { it.join(LOG_MS) }
    } catch (e: IOException) {
      e.rethrowInterrupt()
    }
    return lines.toList()
  }

  private fun connectTo(
      instance: Instance,
      log: ServerLog,
      timeoutMs: Long = limits.connectMs,
  ): CompanionClient {
    val address =
        instance.forwarded(RecipeSynthesizer.COMPANION_PORT)
            ?: throw ServerStartException("Propel does not forward the companion's port")
    val endpoint = CompanionEndpoint(address.host, address.port, token)
    // Until there is a connection, the end of the log is all that tells of the server's. From then
    // on the connection does, and the log may break off for reasons of its own.
    val connecting = AtomicBoolean(true)
    val companion = CompanionClient({ endpoint }, isAlive = { !connecting.get() || log.isRunning })
    val problem =
        when (val outcome = companion.connect(timeoutMs)) {
          is ConnectOutcome.Incompatible -> outcome.message
          ConnectOutcome.Died -> "The server stopped while it was starting"
          ConnectOutcome.TimedOut -> "The Propel Dev companion does not answer"
          ConnectOutcome.Connected -> {
            connecting.set(false)
            if (companion.awaitServerReady(timeoutMs)) return companion
            "The server did not finish starting"
          }
        }
    companion.close()
    throw ServerStartException(problem)
  }

  /**
   * Whether [server] is still there. Where it does not [seem][DevServer.seemsUp] so, lost
   * connections to one that is are made again, for which the companion gets [timeoutMs].
   */
  fun isThere(server: DevServer, timeoutMs: Long = limits.connectMs): Boolean =
      server.seemsUp || recover(server, timeoutMs)

  private fun recover(server: DevServer, timeoutMs: Long): Boolean =
      try {
        val instance = look(server.id)
        if (instance?.isUp != true) false
        else {
          if (!server.log.isRunning) reopen(server.log)
          if (server.companion?.isConnected == false) {
            server.reconnected(connectTo(instance, server.log, timeoutMs))
          }
          true
        }
      } catch (e: IOException) {
        e.rethrowInterrupt()
        false // One that cannot be reached is no use.
      }

  /**
   * Asks a few times, as nothing is lost as long as the server is there. Never wakes Propel:
   * servers do not survive their daemon.
   */
  private fun look(id: String): Instance? {
    repeat(LOOKS - 1) {
      try {
        return client().getInstance(id)
      } catch (_: PropelUnreachableException) {
        Thread.sleep(LOOK_PAUSE_MS)
      }
    }
    return client().getInstance(id)
  }

  /** The server can do without somebody who reads its log. The next look tries again. */
  private fun reopen(log: ServerLog) {
    try {
      log.reopen()
    } catch (e: IOException) {
      e.rethrowInterrupt()
    }
  }

  private companion object {
    const val LOOKS = 3
    const val LOG_MS = 5_000L
    const val LOOK_PAUSE_MS = 200L
  }
}
