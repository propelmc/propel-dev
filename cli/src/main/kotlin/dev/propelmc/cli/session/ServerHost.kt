package dev.propelmc.cli.session

import com.google.gson.JsonObject
import dev.propelmc.cli.config.ModeSelection
import dev.propelmc.cli.config.PropelToml
import dev.propelmc.cli.config.RecipeSynthesizer
import dev.propelmc.cli.gradle.ProjectMetadata
import dev.propelmc.cli.ipc.CompanionClient
import dev.propelmc.cli.ipc.CompanionClient.ConnectOutcome
import dev.propelmc.cli.ipc.CompanionEndpoint
import dev.propelmc.cli.propel.BuildProgress
import dev.propelmc.cli.propel.Instance
import dev.propelmc.cli.propel.PropelClient
import dev.propelmc.cli.propel.PropelException
import dev.propelmc.cli.propel.PropelUnreachableException
import dev.propelmc.cli.propel.SpawnRequest
import dev.propelmc.cli.server.BaseSnapshot
import dev.propelmc.cli.server.BaseSnapshotPreparer
import dev.propelmc.cli.server.EmbeddedJars
import dev.propelmc.cli.ui.TerminalUI
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.HexFormat

/** How long a session waits for what, in milliseconds. Tests wait less. */
internal class SessionLimits(
    /** For the companion to answer. It is up in the snapshot already. */
    val connectMs: Long = 20_000,
    /** For the server to answer after a restore. */
    val readyMs: Long = 60_000,
    /** For another server to make room. */
    val capacityMs: Long = 15_000,
    /** For the state and the build to arrive, for the world to load, and for the plugin to. */
    val deployMs: Long = 60_000,
    /** For the world to be saved before a reload, and compared to what is here. */
    val saveMs: Long = 30_000,
    /** For the same at the end of the session, while somebody waits for their prompt. */
    val finalSaveMs: Long = 15_000,
    /** For everything that happens after Ctrl-C. */
    val shutdownMs: Long = 25_000,
    /** Between two looks at whether the server is still there. */
    val watchMs: Long = 500,
)

/** A server that Propel started, but that the session cannot use. The message is for the user. */
internal class ServerStartException(message: String) : IOException(message)

/**
 * Propel's side of a session: the base snapshot, and the one server restored from it at any time.
 *
 * The server goes by a name that only this project uses. So the session can end a server whose id
 * it never learned, because the call that started it was interrupted, and one that an earlier
 * session left behind.
 */
internal class ServerHost(
    private val projectDir: File,
    private val ui: TerminalUI,
    private val limits: SessionLimits,
    private val embedded: EmbeddedJars,
    private val relay: PortRelay?,
    private val connect: () -> PropelClient,
) : AutoCloseable {
  private val name = "dev-${shortHash(projectDir.canonicalPath)}"
  private val token =
      HexFormat.of().formatHex(ByteArray(TOKEN_BYTES).also(SecureRandom()::nextBytes))
  private var client = connect()

  /** A snapshot that is of no use beyond the server that runs from it. */
  private var disposable: String? = null

  /** Where players join [server]. */
  fun addressOf(server: DevServer) = relay?.address ?: server.game

  fun snapshot(
      recipe: PropelToml,
      metadata: ProjectMetadata,
      selection: ModeSelection,
      onProgress: (BuildProgress) -> Unit,
  ): BaseSnapshot = reconnecting {
    BaseSnapshotPreparer(projectDir.toPath(), it, embedded)
        .prepare(recipe, metadata, selection, onProgress)
  }

  /** Starts a server for [plan] from [base], in place of any other that this project has. */
  fun spawn(base: BaseSnapshot, plan: Plan): DevServer = reconnecting {
    relay?.target = null
    it.killInstance(name)
    val id = base.snapshot.id
    if (disposable != id) dispose()
    if (plan.isSnapshotOwn) disposable = id
    attach(
        it.spawnInstance(
            SpawnRequest(
                snapshot = id,
                name = name,
                metadata = if (plan.hasCompanion) metadata(base) else null,
                timeoutMs = limits.readyMs,
                waitCapacityMs = limits.capacityMs,
            )
        ),
        plan.hasCompanion,
        // The plugin was already there when the snapshot was taken, so it has said something.
        logFrom = if (plan.isNative) 0 else null,
    )
  }

  /**
   * Removes the snapshot that only the server from it needed. Never fails: Propel prunes what stays
   * behind once it has expired.
   */
  fun dispose() {
    val id = disposable ?: return
    disposable = null
    try {
      client.removeSnapshot(id)
    } catch (e: PropelException) {
      ui.warning("Could not remove a snapshot that is no longer needed: ${e.message}")
    }
  }

  /** Puts a fresh server in the place of [server], to which its players are handed over. */
  fun reset(server: DevServer): DevServer {
    server.close()
    return attach(client.resetInstance(server.id, limits.readyMs), withCompanion = true)
  }

  private fun metadata(base: BaseSnapshot) =
      JsonObject().apply {
        addProperty("dev_token", token)
        base.devWorld?.let { addProperty("dev_world", it.name) }
        addProperty("deploy_pending", true)
      }

  private fun attach(
      instance: Instance,
      withCompanion: Boolean,
      logFrom: Long? = null,
  ): DevServer {
    val game =
        instance.forwarded(Instance.GAME_PORT)
            ?: throw ServerStartException("Propel does not forward the game port")
    val log = ServerLog(client, instance.id, ui, logFrom)
    var attached = false
    try {
      val companion = if (withCompanion) connectTo(instance, log) else null
      attached = true
      relay?.target = game
      return DevServer(instance.id, game, log, companion)
    } finally {
      if (!attached) log.close()
    }
  }

  private fun connectTo(instance: Instance, log: ServerLog): CompanionClient {
    val address =
        instance.forwarded(RecipeSynthesizer.COMPANION_PORT)
            ?: throw ServerStartException("Propel does not forward the companion's port")
    val endpoint = CompanionEndpoint(address.host, address.port, token)
    val companion = CompanionClient({ endpoint }, isAlive = { log.isRunning })
    val problem =
        when (val outcome = companion.connect(limits.connectMs)) {
          is ConnectOutcome.Incompatible -> outcome.message
          ConnectOutcome.Died -> "The server stopped while it was starting"
          ConnectOutcome.TimedOut -> "The Propel Dev companion does not answer"
          ConnectOutcome.Connected ->
              if (companion.awaitServerReady(limits.connectMs)) return companion
              else "The server did not finish starting"
        }
    companion.close()
    throw ServerStartException(problem)
  }

  /**
   * Whether [server] is still there, for when it has stopped [seeming][DevServer.seemsUp] so. Lost
   * connections to one that is are made again.
   */
  fun recover(server: DevServer): Boolean =
      try {
        val instance = client.getInstance(server.id)
        if (instance?.isUp == true) {
          if (!server.log.isRunning) server.log.reopen()
          if (server.companion?.isConnected == false) {
            server.reconnected(connectTo(instance, server.log))
          }
          true
        } else false
      } catch (_: IOException) {
        false // Servers do not survive their daemon, and one that cannot be reached is no use.
      }

  /** Ends [server], and whatever else goes by this project's name. Never fails. */
  fun kill(server: DevServer?) {
    relay?.target = null
    server?.close()
    // By its id first: from then on, Propel refuses to finish a reset of it.
    for (id in listOfNotNull(server?.id, name)) {
      try {
        client.killInstance(id)
      } catch (e: PropelException) {
        // One that is gone already is no error, so something else is wrong.
        ui.warning("Could not stop the server: ${e.message}")
        return
      }
    }
  }

  /** Runs [call], and once more when the daemon has gone to sleep or has been replaced. */
  private fun <T> reconnecting(call: (PropelClient) -> T): T =
      try {
        call(client)
      } catch (_: PropelUnreachableException) {
        client.close()
        client = connect()
        call(client)
      }

  /** Comes after the last [kill]. */
  override fun close() {
    relay?.close()
    dispose()
    client.close()
  }

  private companion object {
    const val TOKEN_BYTES = 32
    const val HASH_CHARS = 12

    fun shortHash(text: String): String =
        HexFormat.of()
            .formatHex(MessageDigest.getInstance("SHA-256").digest(text.toByteArray()))
            .take(HASH_CHARS)
  }
}
