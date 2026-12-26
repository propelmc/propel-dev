package dev.propelmc.cli.server

import com.google.gson.Gson
import dev.propelmc.cli.config.PluginJar
import dev.propelmc.cli.config.PropelToml
import dev.propelmc.cli.config.RecipeSynthesizer
import dev.propelmc.cli.propel.BuildProgress
import dev.propelmc.cli.propel.PropelApiException
import dev.propelmc.cli.propel.PropelClient
import dev.propelmc.cli.propel.RequestBody
import dev.propelmc.cli.propel.Snapshot
import java.io.IOException
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap

/** What a warm-up came to. [alreadyWarm]: whether nothing had to be built. */
internal class WarmResult(val snapshot: Snapshot, val alreadyWarm: Boolean)

/**
 * The bare server that all projects with the same one start from. Everybody who looks for it or has
 * it built does it here, and so asks for the same and remembers it under the same key.
 *
 * It has what the project's plugins download, where some do. All that goes into it is in its key:
 * the jars of those plugins and the files that the recipe has for them, by their content. So only a
 * project with the very same ones gets it.
 */
internal class LayerZero(
    private val projectDir: Path,
    private val embedded: EmbeddedJars,
    private val cache: DevCache,
    private val lookup: SnapshotLookup,
) {
  /** The names of the plugins that download, by the digest of the order that has them. */
  private val downloading = ConcurrentHashMap<String, List<String>>()

  /** Why an order with such plugins came to nothing. This session does not try it again. */
  private val failed = ConcurrentHashMap<String, String>()

  /**
   * What Propel is asked for. [server] is what [RecipeSynthesizer.layerZero] makes of a recipe and
   * of the plugins that are [downloading], and [lock] the text of the project's `propel.lock`.
   * Throws a [LocalInputException] when a file that the recipe names cannot be used.
   */
  fun order(
      server: PropelToml,
      lock: String?,
      downloading: List<PluginJar> = emptyList(),
  ): SnapshotOrder {
    val list = Gson().toJson(downloading.map { it.fileName }).toByteArray()
    val order =
        SnapshotOrder.of(
            projectDir,
            server,
            lock?.let(::lockOfServer),
            embedded.companion,
            embedded.agent,
            downloading.associate {
              RecipeSynthesizer.downloadingFrom(it) to RequestBody.of(it.file)
            } + (RecipeSynthesizer.DOWNLOADING to RequestBody.of(list)),
        )
    if (downloading.isNotEmpty()) {
      this.downloading[order.digest] = downloading.map { it.descriptor.name }
    }
    return order
  }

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

  /** Throws a [LayerException] where a plugin did not get what it was to download. */
  fun build(
      client: PropelClient,
      order: SnapshotOrder,
      onProgress: (BuildProgress) -> Unit = {},
  ): Snapshot {
    failed[order.digest]?.let { throw LayerException(it) }
    val snapshot =
        try {
          order.build(client, onProgress)
        } catch (e: PropelApiException) {
          throw refusal(order, e)
        }
    cache.snapshotIds.remember(order.digest, snapshot.id)
    return snapshot
  }

  /** What [e] comes to. Where no plugin was to download, any other server would fail as well. */
  private fun refusal(order: SnapshotOrder, e: PropelApiException): IOException {
    val plugins = downloading[order.digest]
    if (plugins == null || e.code != PropelApiException.BOOT_FAILED) return e
    val problem =
        "${plugins.joinToString()} did not start where it could download what it needs\n" +
            "Is there a connection to the internet? The next session tries it again"
    failed[order.digest] = problem
    return LayerException(problem, e)
  }

  /** Has it there for whoever comes next. Propel is asked to build only what is not there. */
  fun warm(
      client: PropelClient,
      order: SnapshotOrder,
      onProgress: (BuildProgress) -> Unit = {},
  ): WarmResult {
    find(client, order)?.let {
      return WarmResult(it, alreadyWarm = true)
    }
    val built = build(client, order, onProgress)
    return WarmResult(built, alreadyWarm = built.cached)
  }
}
