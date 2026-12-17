package dev.propelmc.cli.server

import dev.propelmc.cli.config.PropelToml
import dev.propelmc.cli.config.RecipeSynthesizer
import dev.propelmc.cli.propel.BuildProgress
import dev.propelmc.cli.propel.PropelClient
import dev.propelmc.cli.propel.Snapshot
import java.nio.file.Path

/** What a warm-up came to. [alreadyWarm]: whether nothing had to be built. */
internal class WarmResult(val snapshot: String, val alreadyWarm: Boolean)

/**
 * The bare server that all projects with the same one start from. Everybody who looks for it or has
 * it built does it here, and so asks for the same and remembers it under the same key.
 */
internal class LayerZero(
    private val projectDir: Path,
    private val embedded: EmbeddedJars,
    private val cache: DevCache,
    private val lookup: SnapshotLookup,
) {
  /**
   * What Propel is asked for. [server] is what [RecipeSynthesizer.layerZero] makes of a recipe, and
   * [lock] the text of the project's `propel.lock`. Throws a [LocalInputException] when a file that
   * the recipe names cannot be used.
   */
  fun order(server: PropelToml, lock: String?): SnapshotOrder =
      SnapshotOrder.of(
          projectDir,
          server,
          lock?.let(::lockOfServer),
          embedded.companion,
          embedded.agent,
      )

  /** Its id, which nobody has asked Propel about. */
  fun remembered(order: SnapshotOrder): String? = cache.snapshotIds.find(order.digest)

  /**
   * The one that is remembered, if Propel still has it. One that is gone is forgotten, so that
   * nobody takes it for there who does not ask.
   */
  fun find(client: PropelClient, order: SnapshotOrder): Snapshot? {
    val id = remembered(order) ?: return null
    lookup.find(client, id)?.let {
      return it
    }
    cache.snapshotIds.forget(order.digest, id)
    return null
  }

  /** Propel called the [snapshot] usable, and then did not restore it. */
  fun markUnusable(order: SnapshotOrder, snapshot: Snapshot) {
    lookup.markUnusable(snapshot.id)
    cache.snapshotIds.forget(order.digest, snapshot.id)
  }

  fun build(
      client: PropelClient,
      order: SnapshotOrder,
      onProgress: (BuildProgress) -> Unit = {},
  ): Snapshot =
      order.build(client, onProgress).also { cache.snapshotIds.remember(order.digest, it.id) }

  /** Has it there for whoever comes next. Propel is asked to build only what is not there. */
  fun warm(
      client: PropelClient,
      order: SnapshotOrder,
      onProgress: (BuildProgress) -> Unit = {},
  ): WarmResult {
    find(client, order)?.let {
      return WarmResult(it.id, alreadyWarm = true)
    }
    val built = build(client, order, onProgress)
    return WarmResult(built.id, alreadyWarm = built.cached)
  }
}
