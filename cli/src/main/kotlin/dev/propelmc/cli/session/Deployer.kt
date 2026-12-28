package dev.propelmc.cli.session

import dev.propelmc.cli.config.LateStart
import dev.propelmc.cli.config.isIn
import dev.propelmc.cli.ipc.CompanionClient
import dev.propelmc.cli.ipc.InstallPluginsRequest
import dev.propelmc.cli.ipc.LoadRequest
import dev.propelmc.cli.ipc.LoadWaitResult
import dev.propelmc.cli.ipc.NotRunning
import dev.propelmc.cli.ipc.TransferResult
import dev.propelmc.cli.ipc.WaitingPlugin
import dev.propelmc.cli.ipc.WorldOpStatus
import dev.propelmc.cli.ipc.WorldWaitResult
import dev.propelmc.cli.ipc.loadFailureHint
import dev.propelmc.cli.ipc.newRequestId
import dev.propelmc.cli.server.BaseSnapshot
import dev.propelmc.cli.server.LocalInputs
import dev.propelmc.cli.sync.BundleWriter
import dev.propelmc.cli.sync.StateSync
import dev.propelmc.cli.sync.SyncPaths
import dev.propelmc.cli.util.rethrowInterrupt
import java.io.File
import java.io.IOException
import java.nio.file.Files

/**
 * Brings the project's state and a build of its plugin, as [plan] has them, into a server fresh
 * from [base]. The order matters: the world has to be loaded before the plugin, whose `onEnable`
 * may hold on to it.
 */
internal class Deployer(
    projectDir: File,
    private val companion: CompanionClient,
    private val plan: Plan,
    private val base: BaseSnapshot,
    private val limits: SessionLimits,
) {
  /** [problem] and [hint] are for the user. If it [isOwn], the project's plugin is the reason. */
  class Failure(val problem: String, val hint: String? = null, val isOwn: Boolean = false)

  private val inputs = LocalInputs(projectDir.toPath())
  private val state = plan.state
  private val plugin = plan.metadata.pluginName
  private val sync = StateSync(state.store, companion, limits.deployMs)

  /** The other plugins that the server has and does not run, once it was asked to load ours. */
  var notRunning: List<NotRunning> = emptyList()
    private set

  /** The ports that the server listens on for nobody but itself, once ours was loaded. */
  var loopbackPorts: List<Int> = emptyList()
    private set

  /** The other plugins that have data which the next server does not get, once ours was loaded. */
  var unkept: List<String> = emptyList()
    private set

  /** What is left of the server's memory, once ours was loaded. Null if it cannot tell. */
  var freeMemoryMib: Int? = null
    private set

  /** Returns why the plugin does not run, or null when it does. */
  fun deploy(): Failure? {
    // Natively all of it was in the snapshot, and the server has started with it.
    if (plan.isNative) return loadPlugin(LoadRequest.ofServer(plugin))
    return try {
      val build = BuildFiles(plan.metadata)
      installWaiting() ?: push(build) ?: loadWorld() ?: loadPlugin(build.loadRequest())
    } catch (e: IOException) {
      e.rethrowInterrupt()
      // A file of the state or of the build could not be read.
      Failure(e.message ?: e.javaClass.simpleName)
    }
  }

  /** Only their jars. They start with the plugin, once they have their data and the world. */
  private fun installWaiting(): Failure? {
    if (base.toInstall.isEmpty()) return null
    val jars =
        base.toInstall.associate {
          "${InstallPluginsRequest.WAITING}/${it.jar.fileName}" to inputs.pathOf(it.jar)
        }
    val waiting = base.toInstall.map(WaitingPlugin::of)
    val request = InstallPluginsRequest(newRequestId(), waiting = waiting)
    val result =
        companion.installPlugins(request, limits.deployMs) { out ->
          val bundle = BundleWriter(out)
          for ((path, jar) in jars) Files.newInputStream(jar).use { bundle.file(path, it) }
          bundle.finish()
        }
    return when (result) {
      is TransferResult.Ok -> null
      is TransferResult.Failed ->
          Failure("The server did not take the plugins that start with yours: ${result.message}")
      TransferResult.TimedOut -> Failure("Sending the plugins that start with yours took too long")
      TransferResult.ServerExited -> GONE
    }
  }

  private fun push(build: BuildFiles): Failure? {
    val scope = state.scopeWith(companion.dependencies)
    val ofRecipe =
        plan.recipe.files
            .filter { file -> scope.plugins.any { file.isIn("${SyncPaths.PLUGINS}/$it") } }
            .associateWith(inputs::pathOf)
    val bare = if (base.isLayered) scope.plugins.toSet() - base.downloaded else emptySet()
    val overruled = state.overruled(plan.recipe.files)
    return when (val result = sync.push(scope, build.files(), ofRecipe, bare, overruled)) {
      is TransferResult.Ok -> null
      is TransferResult.Failed -> Failure("The server did not take the files: ${result.message}")
      TransferResult.TimedOut -> Failure("Sending the world and the plugin took too long")
      TransferResult.ServerExited -> GONE
    }
  }

  private fun loadWorld(): Failure? {
    val request = sync.refreshRequest(state.world)
    companion.sendWorldRefresh(request)
    return when (val result = companion.awaitWorldReport(request.requestId, limits.deployMs)) {
      is WorldWaitResult.Answered ->
          if (result.report.status == WorldOpStatus.OK) null
          else
              Failure(
                  "The world '${state.world.name}' did not load: ${result.report.message}",
                  "${Key.RESET_WORLD.howToAnywhere} starts it over",
              )
      WorldWaitResult.TimedOut -> worldTimedOut()
      WorldWaitResult.ServerExited -> GONE
    }
  }

  private fun worldTimedOut(): Failure {
    val world = "world '${state.world.name}'"
    // They are loaded before the world. Without layers, only the server knows who comes later.
    val late = base.toInstall.filter { it.start == LateStart.AFTER_PLUGIN }
    val others = companion.dependencies - late.map { it.jar.descriptor.name }.toSet()
    return Failure(
        if (others.isEmpty()) "The $world took too long to load"
        else
            "The $world, or a plugin before it (of ${others.joinToString()}), took too long to load"
    )
  }

  private fun loadPlugin(request: LoadRequest): Failure? {
    companion.sendLoadRequest(request)
    val result = companion.awaitReport(request.requestId, limits.deployMs)
    val problem =
        when (result) {
          is LoadWaitResult.Ok -> {
            notRunning = result.report.notRunning
            loopbackPorts = result.report.loopbackPorts
            unkept = result.report.unkept
            freeMemoryMib = result.report.freeMemoryMib
            return null
          }
          is LoadWaitResult.Failed -> {
            notRunning = result.report.notRunning
            "$plugin did not load: ${result.message}"
          }
          LoadWaitResult.TimedOut -> loadTimedOut()
          LoadWaitResult.ServerExited -> "$plugin stopped the server as it loaded"
        }
    val failed = (result as? LoadWaitResult.Failed)?.report?.failedDependency
    val hint = failed?.let {
      "If its data is the reason, ${Key.RESET_DEPENDENCIES.howToAnywhere} starts it over"
    }
    val isOwn = result is LoadWaitResult.Failed && failed == null
    return Failure(problem, hint ?: loadFailureHint(result), isOwn)
  }

  /** Those that start with it are enabled in the same step, before it and after it. */
  private fun loadTimedOut(): String {
    val others = companion.dependencies - plugin
    return if (others.isEmpty()) "$plugin did not load in time"
    else
        "$plugin, or a plugin that starts with it (${others.joinToString()}), took too long to load"
  }

  private companion object {
    val GONE = Failure("The server stopped before the plugin was on it")
  }
}
