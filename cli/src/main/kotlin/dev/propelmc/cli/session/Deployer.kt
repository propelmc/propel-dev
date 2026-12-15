package dev.propelmc.cli.session

import dev.propelmc.cli.config.PropelToml
import dev.propelmc.cli.gradle.ProjectMetadata
import dev.propelmc.cli.ipc.CompanionClient
import dev.propelmc.cli.ipc.LoadRequest
import dev.propelmc.cli.ipc.LoadWaitResult
import dev.propelmc.cli.ipc.TransferResult
import dev.propelmc.cli.ipc.WorldOpStatus
import dev.propelmc.cli.ipc.WorldWaitResult
import dev.propelmc.cli.ipc.loadFailureHint
import dev.propelmc.cli.sync.StateSync
import dev.propelmc.cli.sync.SyncPaths
import java.io.File
import java.io.IOException

/**
 * Brings the project's state and a build of its plugin into a server fresh from the base snapshot.
 * The order matters: the world has to be loaded before the plugin, whose `onEnable` may hold on to
 * it.
 */
internal class Deployer(
    private val projectDir: File,
    private val companion: CompanionClient,
    private val state: DevState,
    private val limits: SessionLimits,
) {
  /** [problem] and [hint] are for the user. */
  class Failure(val problem: String, val hint: String? = null)

  private val sync = StateSync(state.store, companion, limits.deployMs)

  /** Returns why the plugin does not run, or null when it does. */
  fun deploy(recipe: PropelToml, metadata: ProjectMetadata): Failure? =
      try {
        val build = BuildFiles(metadata)
        push(recipe, metadata.pluginName, build) ?: loadWorld() ?: loadPlugin(build.loadRequest())
      } catch (e: IOException) {
        // A file of the state or of the build could not be read.
        Failure(e.message ?: e.javaClass.simpleName)
      }

  /** The same, when the state and the plugin were in the snapshot and the server has started. */
  fun check(metadata: ProjectMetadata): Failure? =
      loadPlugin(LoadRequest.ofServer(metadata.pluginName))

  private fun push(recipe: PropelToml, plugin: String, build: BuildFiles): Failure? {
    val data = "${SyncPaths.PLUGINS}/$plugin/"
    val declared =
        recipe.files
            .filter { it.dest.startsWith(data) }
            .associate { it.dest to File(projectDir, it.src).toPath() }
    return when (val result = sync.push(state.scope, build.files, declared = declared)) {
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
                  "'propel dev clean' starts it over",
              )
      WorldWaitResult.TimedOut -> Failure("The world '${state.world.name}' took too long to load")
      WorldWaitResult.ServerExited -> GONE
    }
  }

  private fun loadPlugin(request: LoadRequest): Failure? {
    val plugin = request.pluginName
    companion.sendLoadRequest(request)
    val result = companion.awaitReport(request.requestId, limits.deployMs)
    val problem =
        when (result) {
          is LoadWaitResult.Ok -> return null
          is LoadWaitResult.Failed -> "$plugin did not load: ${result.message}"
          LoadWaitResult.TimedOut -> "$plugin did not load in time"
          LoadWaitResult.ServerExited -> "$plugin stopped the server as it loaded"
        }
    return Failure(problem, loadFailureHint(result))
  }

  private companion object {
    val GONE = Failure("The server stopped before the plugin was on it")
  }
}
