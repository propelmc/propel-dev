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
  /** Why an order with plugins that download came to nothing. This session tries it once. */
  private val failed = ConcurrentHashMap<String, LayerException>()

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
    return SnapshotOrder.of(
        projectDir,
        server,
        lock?.let(::lockOfServer),
        embedded.companion,
        embedded.agent,
        downloading.associate { RecipeSynthesizer.downloadingFrom(it) to RequestBody.of(it.file) } +
            (RecipeSynthesizer.DOWNLOADING to RequestBody.of(list)),
        downloading.map { it.descriptor.name },
    )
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

  /** Throws a [LayerException] where a server without those that download may still start. */
  fun build(
      client: PropelClient,
      order: SnapshotOrder,
      onProgress: (BuildProgress) -> Unit = {},
  ): Snapshot {
    failed[order.digest]?.let { throw it }
    val snapshot =
        try {
          order.build(client, cache.isRefresh, onProgress)
        } catch (e: PropelApiException) {
          throw refusal(order, e)
        }
    cache.snapshotIds.remember(order.digest, snapshot.id)
    return snapshot
  }

  /**
   * What [e] comes to. Where no plugin was to download, or it was for want of memory, any other
   * server would fail as well. Otherwise the companion has said who did not run, or it was
   * something else.
   */
  private fun refusal(order: SnapshotOrder, e: PropelApiException): IOException {
    val plugins = order.downloading
    if (plugins.isEmpty() || e.code != PropelApiException.BOOT_FAILED || e.isOutOfMemory) return e
    val log = e.serverLog.map { it.trimEnd() }
    val notRun = plugins.filter { name -> log.any { it.endsWith(DID_NOT_RUN + name) } }
    val what =
        if (notRun.isEmpty()) {
          "the server in which ${plugins.joinToString()} can download failed\n${e.message}\n"
        } else {
          "${notRun.joinToString()} did not run in the server that is there to download in\n" +
              "That is so without a connection to the internet, or if a plugin turns itself off. "
        }
    val problem =
        "${what}The next session tries again\n" +
            "For a plugin that downloads nothing, set bake = false under [snapshot] in propel.toml"
    return LayerException(problem, e).also { failed[order.digest] = it }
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

  private companion object {
    /** Before the name of a plugin at the end of a line. Mirror of the companion's. */
    const val DID_NOT_RUN = "Nobody can start from this server, as this plugin did not run in it: "
  }
}
