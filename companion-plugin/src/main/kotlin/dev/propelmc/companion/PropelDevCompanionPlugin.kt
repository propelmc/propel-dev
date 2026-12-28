package dev.propelmc.companion

import dev.propelmc.companion.host.Dependencies
import dev.propelmc.companion.host.InnerPluginHost
import dev.propelmc.companion.host.PluginInstaller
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

  private var metadata: MdsClient? = null
  private var messageHandler: CompanionMessageHandler? = null
  private var socketServer: CompanionSocketServer? = null
  private var worldSync: WorldSyncHandler? = null
  private var installer: PluginInstaller? = null
  private val watchdog by lazy { Watchdog(server.javaClass.classLoader) }
  private val unkept by lazy { UnkeptData(server, dependencies, companion = name) }
  private val dependencies by lazy {
    Dependencies(server, logger, File(serverRoot(), "$STATE_DIR/${Dependencies.DIRECTORY}"))
  }

  override fun onEnable() {
    val loginLatch =
        DeployLoginLatch(server.pluginManager, logger, refresh = { metadata?.refresh() })
    // Brings the session's token after a restore. The snapshot never holds one.
    val metadata =
        MdsClient(logger, onChange = { loginLatch.observe(it.version, it.deployPending) })
    this.metadata = metadata
    val socket = buildSocketServer(metadata)
    val handler = buildHandler(socket, loginLatch)
    messageHandler = handler
    socketServer = socket
    val otherDimensions = OtherDimensions(server)
    val threads = WorldSyncHandler.Threads(main = ::runOnMainThread, background = ::runInBackground)
    worldSync =
        WorldSyncHandler(
            server,
            serverRoot(),
            logger,
            ipc = socket,
            threads,
            otherDimensions,
            dependencies,
            unkept,
        )
    installer = PluginInstaller(server, serverRoot(), logger, ipc = socket, threads, dependencies)

    val legacyMaterials = LegacyMaterials()
    val router = DevWorldRouter(server) { metadata.current.devWorld }
    listOf(
            ErrorCatcher(this),
            AutoOpListener(),
            SaveProtectionListener(handler),
            loginLatch,
            otherDimensions,
            legacyMaterials,
        )
        .plus(router.listeners())
        .forEach { server.pluginManager.registerEvents(it, this) }
    ConnectionListeners.find(server.javaClass.classLoader)?.let {
      ConnectionHold(loginLatch, it, logger).start()
    }
    onceStarted {
      dependencies.serverStarted(this)
      if (dependencies.areToCome) legacyMaterials.prepare()
      socket.markServerReady()
    }
    // Nothing while the snapshot is built, but a server in native mode may start with it.
    metadata.refresh()
    // Last: nothing can connect before everything above is in place. A port already in use throws,
    // and Paper logs it and disables the companion.
    val port = socket.start()
    logger.info("Listening for the propel-dev CLI on port $port")
  }

  /**
   * ServerLoadEvent fires once every plugin is loaded and the server is fully started; onEnable is
   * too early. Readiness is an explicit message, never inferred from the connection.
   */
  private fun onceStarted(task: () -> Unit) {
    server.pluginManager.registerEvents(
        object : Listener {
          @EventHandler
          fun onServerLoad(@Suppress("UNUSED_PARAMETER") event: ServerLoadEvent) = task()
        },
        this,
    )
  }

  /**
   * `/propeldev warmup-world`, which the base snapshot runs as a warmup command where the CLI's
   * `SnapshotTuning` asks for it.
   */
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
    // The developer's plugin first: its onDisable is where it saves. Paper disables the plugins in
    // its list, last first, so this one is done, except where the list could not be found.
    try {
      messageHandler?.hostOrNull?.shutdown()
    } finally {
      socketServer?.close()
      socketServer = null
      dependencies.setAside(this)
    }
  }

  private fun buildHandler(ipc: CompanionSocketServer, loginLatch: DeployLoginLatch) =
      CompanionMessageHandler(
          this,
          hostProvider = {
            InnerPluginHost(
                server,
                javaClass.classLoader,
                ReflectionProbe.probe(server),
                logger,
                dependencies,
            )
          },
          ipc = ipc,
          loginLatch = loginLatch,
          beforeWorld = dependencies::startBeforeWorld,
          notRunning = dependencies::notRunning,
          unkept = unkept::withData,
      )

  /**
   * The socket endpoint with every message hopped onto the server main thread before it reaches the
   * handler, whose state is main-thread-confined. The handler is assigned before the socket starts.
   */
  private fun buildSocketServer(metadata: MdsClient): CompanionSocketServer =
      CompanionSocketServer(
          logger,
          tokenProvider = { metadata.refresh().devToken },
          dependencies = { dependencies.names },
          messages =
              CompanionMessages(
                  onStatus = onMainThread(CompanionMessageHandler::handleStatus),
                  onLoad = onMainThread(CompanionMessageHandler::handleLoadRequest),
                  onInstantSwap = onMainThread(CompanionMessageHandler::handleInstantSwap),
                  onWorldRefresh = onMainThread(CompanionMessageHandler::handleWorldRefresh),
                  onWorldWarmup = onMainThread(CompanionMessageHandler::handleWorldWarmup),
                  onPushFiles = { request, files -> sync().handlePush(request, files) },
                  onInstallPlugins = { request, files -> installer().handle(request, files) },
                  onPullDelta = { runOnMainThread { sync().handlePull(it) } },
                  onDeployComplete = {
                    metadata.refresh()
                    runOnMainThread {
                      unkept.deployed()
                      handler().handleDeployComplete()
                    }
                  },
                  onDeployFailed = {
                    metadata.refresh()
                    runOnMainThread { handler().handleDeployFailed() }
                  },
              ),
      )

  private fun <T> onMainThread(handle: CompanionMessageHandler.(T) -> Unit): (T) -> Unit =
      { value ->
        runOnMainThread { handler().handle(value) }
      }

  private fun runOnMainThread(task: () -> Unit) {
    server.scheduler.runTask(this) { -> watchdog.lookAwayFor(task) }
  }

  private fun runInBackground(task: () -> Unit) {
    server.scheduler.runTaskAsynchronously(this, task)
  }

  private fun handler() =
      checkNotNull(messageHandler) { "message before the companion was enabled" }

  private fun sync() = checkNotNull(worldSync) { "message before the companion was enabled" }

  private fun installer() = checkNotNull(installer) { "message before the companion was enabled" }

  /** `<root>/plugins/<name>` is the data folder, so the root is two levels up. */
  private fun serverRoot(): File = dataFolder.absoluteFile.parentFile.parentFile

  internal companion object {
    /** What the session keeps in the server's directory. `.propel` is Propel's own. */
    const val STATE_DIR = ".propel-dev"

    const val WARMUP_WORLD = "warmup-world"

    /** Mirror of the CLI's `RecipeSynthesizer` warmup `expect`. */
    const val WARMUP_DONE = "World warmup done"
  }
}
