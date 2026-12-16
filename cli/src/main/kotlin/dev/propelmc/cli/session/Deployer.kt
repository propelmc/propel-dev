package dev.propelmc.cli.session

import dev.propelmc.cli.config.RecipePaths
import dev.propelmc.cli.ipc.CompanionClient
import dev.propelmc.cli.ipc.InstallPluginsRequest
import dev.propelmc.cli.ipc.LoadRequest
import dev.propelmc.cli.ipc.LoadWaitResult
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

/**
 * Brings the project's state and a build of its plugin, as [plan] has them, into a server fresh
 * from [base]. The order matters: the world has to be loaded before the plugin, whose `onEnable`
 * may hold on to it.
 */
internal class Deployer(
    private val projectDir: File,
    private val companion: CompanionClient,
    private val plan: Plan,
    private val base: BaseSnapshot,
    private val limits: SessionLimits,
) {
  /** [problem] and [hint] are for the user. */
  class Failure(val problem: String, val hint: String? = null)

  private val state = plan.state
  private val plugin = plan.metadata.pluginName
  private val sync = StateSync(state.store, companion, limits.deployMs)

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
    val inputs = LocalInputs(projectDir.toPath())
    val jars =
        base.toInstall.associate {
          "${InstallPluginsRequest.WAITING}/${it.fileName}" to inputs.jarOf(it).body
        }
    val waiting = base.toInstall.map(WaitingPlugin::of)
    val request = InstallPluginsRequest(newRequestId(), waiting = waiting)
    val result =
        companion.installPlugins(request, limits.deployMs) { out ->
          val bundle = BundleWriter(out)
          for ((path, jar) in jars) jar.open().use { bundle.file(path, it) }
          bundle.finish()
        }
    return when (result) {
      is TransferResult.Ok -> null
      is TransferResult.Failed ->
          Failure("The server did not take the plugins yours builds on: ${result.message}")
      TransferResult.TimedOut -> Failure("Sending the plugins yours builds on took too long")
      TransferResult.ServerExited -> GONE
    }
  }

  private fun push(build: BuildFiles): Failure? {
    val scope = state.scopeWith(companion.dependencies)
    val declared =
        plan.recipe.files
            .mapNotNull { file -> RecipePaths.normalize(file.dest)?.let { it to file.src } }
            .filter { (dest) -> scope.plugins.any { dest.startsWith("${SyncPaths.PLUGINS}/$it/") } }
            .associate { (dest, src) -> dest to File(projectDir, src).toPath() }
    return when (val result = sync.push(scope, build.files(), declared, isBare = base.isLayered)) {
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
                  "${Key.RESET_WORLD.howTo} starts it over",
              )
      WorldWaitResult.TimedOut -> Failure("The world '${state.world.name}' took too long to load")
      WorldWaitResult.ServerExited -> GONE
    }
  }

  private fun loadPlugin(request: LoadRequest): Failure? {
    companion.sendLoadRequest(request)
    val result = companion.awaitReport(request.requestId, limits.deployMs)
    val problem =
        when (result) {
          is LoadWaitResult.Ok -> return null
          is LoadWaitResult.Failed -> "$plugin did not load: ${result.message}"
          LoadWaitResult.TimedOut -> "$plugin did not load in time"
          LoadWaitResult.ServerExited -> "$plugin stopped the server as it loaded"
        }
    val failed = (result as? LoadWaitResult.Failed)?.report?.failedDependency
    val hint = failed?.let {
      "If its data is the reason, ${Key.RESET_DEPENDENCIES.howTo} starts it over"
    }
    return Failure(problem, hint ?: loadFailureHint(result))
  }

  private companion object {
    val GONE = Failure("The server stopped before the plugin was on it")
  }
}
