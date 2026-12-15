package dev.propelmc.companion

import dev.propelmc.companion.host.InnerPluginHost
import dev.propelmc.companion.host.ReflectionProbe
import java.io.File
import org.bukkit.command.Command
import org.bukkit.command.CommandSender
import org.bukkit.event.EventHandler
import org.bukkit.event.Listener
import org.bukkit.event.server.ServerLoadEvent
import org.bukkit.plugin.java.JavaPlugin

/**
 * The companion's entry point. It is baked into the base snapshot, so everything here runs once per
 * snapshot and every restored server starts with it already up. Open only for MockBukkit, which
 * loads a plugin through a subclass.
 */
open class PropelDevCompanionPlugin : JavaPlugin() {

  /**
   * The session token the CLI must present, or null while none is known, which refuses every
   * connection. The snapshot never holds one: it is read from Propel's metadata service after a
   * restore.
   */
  @Volatile internal var sessionToken: String? = null

  private var messageHandler: CompanionMessageHandler? = null
  private var socketServer: CompanionSocketServer? = null

  override fun onEnable() {
    val socket = buildSocketServer()
    val handler =
        CompanionMessageHandler(
            this,
            hostProvider = {
              InnerPluginHost(server, javaClass.classLoader, ReflectionProbe.probe(server), logger)
            },
            ipc = socket,
        )
    messageHandler = handler
    socketServer = socket

    server.pluginManager.registerEvents(ErrorCatcher(this), this)
    server.pluginManager.registerEvents(AutoOpListener(serverRoot()), this)
    server.pluginManager.registerEvents(SaveProtectionListener(handler), this)
    // ServerLoadEvent fires once every plugin is loaded and the server is fully started; onEnable
    // is too early. Readiness is an explicit message, never inferred from the connection.
    server.pluginManager.registerEvents(
        object : Listener {
          @EventHandler
          fun onServerLoad(@Suppress("UNUSED_PARAMETER") event: ServerLoadEvent) {
            socket.markServerReady()
          }
        },
        this,
    )
    // Last: nothing can connect before everything above is in place. A port already in use throws,
    // and Paper logs it and disables the companion.
    val port = socket.start()
    logger.info("Listening for the propel-dev CLI on port $port")
  }

  /** `/propeldev warmup-world`, which the base snapshot runs as a warmup command. */
  override fun onCommand(
      sender: CommandSender,
      command: Command,
      label: String,
      args: Array<out String>,
  ): Boolean {
    if (args.singleOrNull() != WARMUP_WORLD) return false // Bukkit prints the usage line.
    when (val outcome = WorldRefresher(this, serverRoot()).warmup()) {
      is WorldRefresher.Outcome.Ok -> sender.sendMessage("$WARMUP_DONE in ${outcome.durationMs} ms")
      is WorldRefresher.Outcome.Failed ->
          sender.sendMessage("World warmup failed: ${outcome.message}")
    }
    return true
  }

  override fun onTabComplete(
      sender: CommandSender,
      command: Command,
      alias: String,
      args: Array<out String>,
  ): List<String> =
      if (args.size == 1 && WARMUP_WORLD.startsWith(args[0])) listOf(WARMUP_WORLD) else emptyList()

  override fun onDisable() {
    // The developer's plugin first: its onDisable is where it saves. Paper disables only plugins it
    // loaded itself.
    try {
      messageHandler?.hostOrNull?.shutdown()
    } finally {
      socketServer?.close()
      socketServer = null
    }
  }

  /**
   * The socket endpoint with every message hopped onto the server main thread before it reaches the
   * handler, whose state is main-thread-confined. The handler is assigned before the socket starts.
   */
  private fun buildSocketServer(): CompanionSocketServer =
      CompanionSocketServer(
          logger,
          tokenProvider = { sessionToken },
          messages =
              CompanionMessages(
                  onStatus = onMainThread(CompanionMessageHandler::handleStatus),
                  onLoad = onMainThread(CompanionMessageHandler::handleLoadRequest),
                  onInstantSwap = onMainThread(CompanionMessageHandler::handleInstantSwap),
                  onWorldRefresh = onMainThread(CompanionMessageHandler::handleWorldRefresh),
                  onWorldWarmup = onMainThread(CompanionMessageHandler::handleWorldWarmup),
              ),
      )

  private fun <T> onMainThread(handle: CompanionMessageHandler.(T) -> Unit): (T) -> Unit =
      { value ->
        val handler = checkNotNull(messageHandler) { "message before the companion was enabled" }
        server.scheduler.runTask(this, Runnable { handler.handle(value) })
      }

  /** `<root>/plugins/<name>` is the data folder, so the root is two levels up. */
  private fun serverRoot(): File = dataFolder.absoluteFile.parentFile.parentFile

  internal companion object {
    const val WARMUP_WORLD = "warmup-world"

    /** Mirror of the CLI's `RecipeSynthesizer` warmup `expect`. */
    const val WARMUP_DONE = "World warmup done"
  }
}
