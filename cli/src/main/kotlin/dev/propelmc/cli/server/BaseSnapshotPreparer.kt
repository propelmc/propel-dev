package dev.propelmc.cli.server

import com.google.gson.Gson
import dev.propelmc.cli.config.DevWorld
import dev.propelmc.cli.config.PluginSource
import dev.propelmc.cli.config.RecipeSynthesizer
import dev.propelmc.cli.config.ReloadMode
import dev.propelmc.cli.config.SnapshotTuning
import dev.propelmc.cli.config.SynthesizedRecipe
import dev.propelmc.cli.gradle.ProjectMetadata
import dev.propelmc.cli.ipc.WaitingPlugin
import dev.propelmc.cli.propel.BuildProgress
import dev.propelmc.cli.propel.PropelClient
import dev.propelmc.cli.propel.RequestBody
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap

/**
 * Has Propel build the base snapshot as a whole: the project's server with the companion and the
 * agent in it. Propel knows a request it has seen before, so this costs next to nothing when
 * nothing changed. [LayeredSnapshotPreparer] makes do with less where it can.
 *
 * The project's `propel.lock` is honoured as `propel build` would, but never written: the recipe
 * that is built here is not the project's own.
 */
internal class BaseSnapshotPreparer(
    private val projectDir: Path,
    private val embedded: EmbeddedJars,
    private val cache: DevCache,
    private val tuning: SnapshotTuning,
) {
  /** By the dependencies it takes over. To make one takes longer than all else before a request. */
  private val companions = ConcurrentHashMap<List<String>, ByteArray>()

  /** [onProgress] hears of each upload and then of each step of the build. */
  fun prepare(
      client: PropelClient,
      server: ProjectServer,
      onProgress: (BuildProgress) -> Unit = {},
  ): BaseSnapshot {
    val (order, devWorld) = order(server)
    val snapshot = order.build(client, onProgress)
    // Natively there is another one for each build, which nobody looks for before it is made.
    if (server.selection.mode == ReloadMode.DYNAMIC) {
      cache.snapshotIds.remember(order.digest, snapshot.id)
    }
    return BaseSnapshot(snapshot, devWorld)
  }

  /** The snapshot that [prepare] is likely to come to, or null when it may have to be built. */
  fun remembered(server: ProjectServer): RememberedSnapshot? {
    if (server.selection.mode == ReloadMode.NATIVE) return null
    val (order, devWorld) = order(server)
    return cache.snapshotIds.find(order.digest)?.let {
      RememberedSnapshot(order.digest, it, devWorld)
    }
  }

  private fun order(server: ProjectServer): Pair<SnapshotOrder, DevWorld?> {
    val synthesized =
        RecipeSynthesizer(server.jars, tuning)
            .synthesize(server.recipe, server.metadata, server.selection)
    val order =
        SnapshotOrder.of(
            projectDir,
            synthesized.recipe,
            server.lock,
            companion(server.metadata),
            embedded.agent,
            waiting(synthesized),
        )
    return order to synthesized.devWorld
  }

  /**
   * The jars of the plugins that wait, but for the project's own ones, and the list of them all.
   */
  private fun waiting(synthesized: SynthesizedRecipe): Map<String, RequestBody> {
    val waiting = synthesized.waiting ?: return emptyMap()
    val list = Gson().toJson(waiting.map(WaitingPlugin::of))
    return waiting
        .filter { it.source is PluginSource.Remote }
        .associate { RecipeSynthesizer.sourceOf(it) to RequestBody.of(it.file) } +
        (RecipeSynthesizer.WAITING_LIST to RequestBody.of(list.toByteArray()))
  }

  /**
   * The plugin's dependencies become the companion's, so that Paper loads them first, and the
   * companion knows whose data to look after. Only as `softdepend`: with a `depend` that isn't
   * there, Paper would refuse to load the companion, and nobody would be left to say which plugin
   * is missing. The companion does, when it loads the developer's plugin.
   */
  private fun companion(metadata: ProjectMetadata): ByteArray {
    if (metadata.buildsOn.isEmpty()) return embedded.companion
    return companions.computeIfAbsent(metadata.buildsOn) {
      CompanionJarRewriter.rewrite(embedded.companion, depend = emptyList(), softdepend = it)
    }
  }
}
