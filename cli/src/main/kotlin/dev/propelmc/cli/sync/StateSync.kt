package dev.propelmc.cli.sync

import dev.propelmc.cli.config.DevWorld
import dev.propelmc.cli.config.FileCopy
import dev.propelmc.cli.config.RecipeSynthesizer
import dev.propelmc.cli.config.mergedWith
import dev.propelmc.cli.config.path
import dev.propelmc.cli.ipc.CompanionClient
import dev.propelmc.cli.ipc.FilesPushed
import dev.propelmc.cli.ipc.PullDeltaRequest
import dev.propelmc.cli.ipc.PushFilesRequest
import dev.propelmc.cli.ipc.TransferResult
import dev.propelmc.cli.ipc.WorldRefreshRequest
import dev.propelmc.cli.ipc.newRequestId
import dev.propelmc.cli.world.AppliedDelta
import dev.propelmc.cli.world.DevWorldStore
import dev.propelmc.cli.world.SyncScope
import java.nio.file.Files
import java.nio.file.Path

/**
 * Carries the project's persistent state into a fresh server and back out of one that is about to
 * go: the dev world, its players, the data of the plugin and of those that start with it, and the
 * operators.
 *
 * In a new server the order is [push], the world refresh, the load, and only then is the deploy
 * complete. Before a server goes, [pull].
 */
internal class StateSync(
    private val store: DevWorldStore,
    private val companion: CompanionClient,
    private val timeoutMs: Long = TIMEOUT_MS,
) {
  /**
   * [changes] were applied. [skipped] files have names that only the server can have, and the
   * plugins [lost] have changed data that is not kept. Neither is what has changed in [lostFiles],
   * which are in the server's directory.
   */
  data class Pulled(
      val changes: AppliedDelta,
      val skipped: List<String>,
      val lost: List<String>,
      val lostFiles: List<String> = emptyList(),
  )

  /**
   * Sends the state of [scope] and the files of the plugin's [build], by the name each gets in
   * [guestBuildPath].
   *
   * [ofRecipe] is what the recipe copies into these plugins' data, with the source of each. Whose
   * files win is told by [mergedWith]. Where the state has nothing, the server has the recipe's
   * already, beside what the plugin made there itself. But of the plugins that are [bare] it has
   * none, and gets them all. What is [overruled] stays here.
   */
  fun push(
      scope: SyncScope,
      build: Map<String, Path> = emptyMap(),
      ofRecipe: Map<FileCopy, Path> = emptyMap(),
      bare: Set<String> = emptySet(),
      overruled: Set<String> = emptySet(),
  ): TransferResult<FilesPushed> {
    val kept = store.files(scope) - overruled
    val roots = bare.map { "${SyncPaths.PLUGINS}/$it" }.toSet() + kept.keys.map(SyncPaths::rootOf)
    val state =
        ofRecipe.keys
            .filter { SyncPaths.rootOf(it.path) in roots }
            .mergedWith(kept, ofRecipe::getValue)
    val files = state + build.mapKeys { (name, _) -> "${SyncPaths.BUILD}/$name" }
    val request = PushFilesRequest(newRequestId(), scope.world, scope.plugin)
    return companion.pushFiles(request, timeoutMs) { out ->
      val bundle = BundleWriter(out)
      for ((path, file) in files) Files.newInputStream(file).use { bundle.file(path, it) }
      bundle.finish()
    }
  }

  /** Fetches what has changed and puts it in place, all of it or nothing. */
  fun pull(scope: SyncScope): TransferResult<Pulled> {
    val request = PullDeltaRequest(newRequestId(), scope.world, scope.plugin, store.manifest(scope))
    return companion.pullDelta(request, timeoutMs) { header, bundle ->
      Pulled(store.apply(scope, bundle), header.skipped, header.lost, header.lostFiles)
    }
  }

  /**
   * The same from a server that goes on, and is not stopped for it: what its disk has by now. A
   * server saves its worlds by itself every few minutes. True if anything has changed.
   */
  fun copy(scope: SyncScope): TransferResult<Boolean> {
    val manifest = store.manifest(scope, rereadAll = false)
    val request =
        PullDeltaRequest(newRequestId(), scope.world, scope.plugin, manifest, running = true)
    return companion.pullDelta(request, timeoutMs) { header, bundle ->
      val isNews = header.changed + header.deleted > 0
      if (isNews) store.apply(scope, bundle)
      isNews
    }
  }

  /** Loads the world that was pushed, or generates it when the project has none yet. */
  fun refreshRequest(world: DevWorld): WorldRefreshRequest {
    val exists = store.hasOverworld(world.name)
    return WorldRefreshRequest(
        newRequestId(),
        world.name,
        generation = if (exists) null else world.generation.mapValues { it.value.toString() },
    )
  }

  companion object {
    private const val TIMEOUT_MS = 60_000L

    /** Where the file that [push] sent as [name] is inside the server. */
    fun guestBuildPath(name: String): String =
        "${RecipeSynthesizer.GUEST_SERVER_DIR}/.propel-dev/build/$name"
  }
}
