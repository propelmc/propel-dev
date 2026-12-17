package dev.propelmc.cli.server

import dev.propelmc.cli.config.Layering
import dev.propelmc.cli.config.ModeSelection
import dev.propelmc.cli.config.PluginSource
import dev.propelmc.cli.config.PropelToml
import dev.propelmc.cli.config.RecipeSynthesizer
import dev.propelmc.cli.config.SnapshotTuning
import dev.propelmc.cli.gradle.ProjectMetadata
import dev.propelmc.cli.propel.BuildProgress
import dev.propelmc.cli.propel.PropelApiException
import dev.propelmc.cli.propel.PropelClient
import dev.propelmc.cli.propel.Snapshot
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap

/** Whether a session makes its snapshot in layers, where that comes to the same. */
internal enum class LayerPolicy {
  /** The user wants none. */
  NEVER,

  /**
   * Yes, but a project with a layer 1 of its own has to find layer 0 made. To build the server as a
   * whole takes one start, and to make both layers takes two.
   */
  ON_WARM,

  /** Yes, also when both have to be made first. */
  ALWAYS,
}

/**
 * A session's way to a [BaseSnapshot]: in layers where that comes to the same, and otherwise as one
 * build with everything in it.
 */
internal class BaseSnapshots(
    private val projectDir: Path,
    embedded: EmbeddedJars,
    private val cache: DevCache,
    private val tuning: SnapshotTuning,
    private val policy: LayerPolicy,
) {
  private val servers = ProjectServers(projectDir, cache)
  private val lookup = SnapshotLookup()
  private val layerZero = LayerZero(projectDir, embedded, cache, lookup)
  private val inLayers =
      LayeredSnapshotPreparer(
          projectDir,
          layerZero,
          lookup,
          makesBoth = policy == LayerPolicy.ALWAYS,
      )
  private val asWhole = BaseSnapshotPreparer(projectDir, embedded, cache, tuning)

  /**
   * What this session could make no layer 1 of, and why not. [DevCache] has what the others say.
   */
  private val failed = ConcurrentHashMap<String, String>()
  private val told = mutableSetOf<String>()

  /**
   * [builder] is the server to make it in, should that take one. [onProgress] hears of a look into
   * the plugins, and of each upload and each step of a build.
   */
  fun prepare(
      client: PropelClient,
      recipe: PropelToml,
      metadata: ProjectMetadata,
      selection: ModeSelection,
      builder: Builder,
      onProgress: (BuildProgress) -> Unit = {},
  ): Prepared {
    val server = servers.get(client, recipe, metadata, selection, onProgress)
    var toWarm: SnapshotOrder? = null
    val reason =
        when (val layering = layering(server)) {
          is Layering.Refused -> layering.reason
          is Layering.Layers -> {
            val work = inLayers.Work(layering, server.lock)
            problemOf(work)
                ?: try {
                  inLayers.prepare(client, work, builder, onProgress)?.let {
                    return it
                  }
                  toWarm = work.order
                  FIRST_TIME
                } catch (e: LayerException) {
                  remember(work, e)
                } catch (e: PropelApiException) {
                  if (!e.isCapacityExhausted || builder.isBeside) throw e
                  "there is no room for a server to prepare it in"
                }
          }
        }
    val whole = asWhole.prepare(client, server, onProgress)
    return Prepared(whole.copy(notLayered = reason?.takeIf(told::add), toWarm = toWarm))
  }

  /** Why the layers of [work] would come to nothing, as far as anybody has tried. */
  private fun problemOf(work: LayeredSnapshotPreparer.Work): String? =
      failed[work.digest] ?: cache.layerProblems.find(work.digest)

  private fun remember(work: LayeredSnapshotPreparer.Work, problem: LayerException): String {
    failed[work.digest] = problem.reason
    if (problem.isLasting) cache.layerProblems.remember(work.digest, problem.reason)
    return problem.reason
  }

  private fun layering(server: ProjectServer): Layering =
      if (policy == LayerPolicy.NEVER) Layering.Refused(reason = null)
      else
          RecipeSynthesizer(server.jars, tuning)
              .layers(server.recipe, server.metadata, server.selection)

  /**
   * The snapshot that [prepare] is likely to come to, or null when it may have to be built. Asks
   * nobody, Propel included, so whoever wants to use it has to [look] whether it is still there.
   */
  fun remembered(
      recipe: PropelToml,
      metadata: ProjectMetadata,
      selection: ModeSelection,
  ): RememberedSnapshot? {
    val server = servers.remembered(recipe, metadata, selection) ?: return null
    val layers = layering(server) as? Layering.Layers ?: return asWhole.remembered(server)
    val work = inLayers.Work(layers, server.lock)
    if (problemOf(work) != null) return asWhole.remembered(server)
    return inLayers.remembered(work)
        // The session before may have ended sooner than its warm-up.
        ?: asWhole
            .remembered(server)
            ?.takeIf { policy == LayerPolicy.ON_WARM }
            ?.copy(toWarm = work.order)
  }

  /** Has the layer 0 of [BaseSnapshot.toWarm] made. Any thread may call it. */
  fun warm(client: PropelClient, order: SnapshotOrder): WarmResult = layerZero.warm(client, order)

  /** The [known] snapshot, if a server can be restored from it. */
  fun look(client: PropelClient, known: RememberedSnapshot): Snapshot? =
      lookup.find(client, known.idOrName)

  /** Propel did not restore a server from it after all, so the next one has to be another. */
  fun markUnusable(base: BaseSnapshot) = lookup.markUnusable(base.snapshot.id)

  /**
   * Whether all that a server from [base] gets is still here. The jars from elsewhere are in the
   * cache, which may be deleted at any time.
   */
  fun isComplete(base: BaseSnapshot): Boolean =
      base.toInstall.all { it.source !is PluginSource.Remote || cache.blobs.isSound(it.file) }

  private companion object {
    const val FIRST_TIME =
        "faster the first time. The server that all projects share follows in the background"
  }
}
