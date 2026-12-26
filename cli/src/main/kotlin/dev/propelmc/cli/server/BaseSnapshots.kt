package dev.propelmc.cli.server

import dev.propelmc.cli.config.Layering
import dev.propelmc.cli.config.ModeSelection
import dev.propelmc.cli.config.PluginSource
import dev.propelmc.cli.config.PluginSplit
import dev.propelmc.cli.config.PropelToml
import dev.propelmc.cli.config.RecipeSynthesizer
import dev.propelmc.cli.config.SnapshotTuning
import dev.propelmc.cli.gradle.ProjectMetadata
import dev.propelmc.cli.propel.BuildProgress
import dev.propelmc.cli.propel.PropelApiException
import dev.propelmc.cli.propel.PropelClient
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap

/** Whether a session makes its snapshot in layers, where that comes to the same. */
internal enum class LayerPolicy {
  /** The user wants none. */
  NEVER,

  /**
   * Yes, but a project with a layer 1 of its own has to find layer 0 made for its first server. To
   * build that as a whole takes one server and one snapshot of it, and to make both layers takes
   * two of each. What was built so serves for as long as nothing in it changes, and only then is
   * layer 1 made, with whatever it takes.
   */
  ON_WARM,

  /** Yes, also when both have to be made first, or when there is one that was built as a whole. */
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
    val tuning: SnapshotTuning,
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
          alwaysMakesBoth = policy == LayerPolicy.ALWAYS,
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
    val attempt =
        when (val layering = layering(server)) {
          is Layering.Refused -> Attempt.Failed(layering.reason)
          is Layering.Layers ->
              attempt(client, server, inLayers.Work(layering, server.lock), builder, onProgress)
        }
    return when (attempt) {
      is Attempt.Made -> attempt.prepared
      is Attempt.Failed -> {
        builder.makeWay(null)
        val whole = asWhole.prepare(client, server, onProgress)
        // Once for one that is there already, and whenever somebody has waited for it.
        val reason = attempt.reason?.takeIf { told.add(it) || !whole.snapshot.cached }
        Prepared(
            whole.copy(
                notLayered = reason,
                notLayeredInFull = attempt.inFull,
                toWarm = attempt.toWarm,
            )
        )
      }
    }
  }

  private sealed interface Attempt {
    class Made(val prepared: Prepared) : Attempt

    /** All as [BaseSnapshot] has them, but for a [reason] that is no news. */
    class Failed(
        val reason: String?,
        val inFull: String? = null,
        val toWarm: SnapshotOrder? = null,
    ) : Attempt
  }

  private fun attempt(
      client: PropelClient,
      server: ProjectServer,
      work: LayeredSnapshotPreparer.Work,
      builder: Builder,
      onProgress: (BuildProgress) -> Unit,
  ): Attempt {
    problemOf(work)?.let {
      return Attempt.Failed(it)
    }
    known(server, work)
        .firstNotNullOfOrNull { look(client, it) }
        ?.let {
          return Attempt.Made(Prepared(it))
        }
    return try {
      inLayers.prepare(client, work, builder, onProgress)?.let(Attempt::Made)
          ?: Attempt.Failed(NO_LAYER_ZERO, toWarm = work.order)
    } catch (e: LayerException) {
      val said = (e.cause as? PropelApiException)?.message
      Attempt.Failed(remember(work, e), said?.takeIf { it !in e.reason })
    } catch (e: PropelApiException) {
      if (!e.isCapacityExhausted || builder.isBeside) throw e
      Attempt.Failed("there is no room for a server to prepare it in")
    }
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
   * The snapshots that [prepare] would be content with, the best first. In layers it comes to the
   * first that is still there, and may have to make one if none is. Otherwise there is one at most,
   * and Propel may have a newer one for it. Asks nobody, Propel included, so whoever wants to use
   * one has to [look].
   */
  fun remembered(
      recipe: PropelToml,
      metadata: ProjectMetadata,
      selection: ModeSelection,
  ): Sequence<RememberedSnapshot> {
    val server = servers.remembered(recipe, metadata, selection) ?: return emptySequence()
    val work =
        (layering(server) as? Layering.Layers)
            ?.let { inLayers.Work(it, server.lock) }
            ?.takeIf { problemOf(it) == null }
            ?: return listOfNotNull(asWhole.remembered(server)).asSequence()
    return known(server, work)
  }

  /**
   * As [remembered], for a server that can be made in layers. The one that was built as a whole is
   * worked out only for those who get that far, as it takes another look at every file.
   */
  private fun known(server: ProjectServer, work: LayeredSnapshotPreparer.Work) = sequence {
    inLayers.remembered(work)?.let { yield(it) }
    if (policy == LayerPolicy.ON_WARM && work.hasUpperLayer) {
      rememberedWhole(server)?.let { yield(it.copy(toWarm = work.order)) }
    }
  }

  /**
   * Null also when the server cannot be built as a whole, such as with a directory in `plugins`
   * that is empty. That is no reason against layers, and is said if it has to be built so.
   */
  private fun rememberedWhole(server: ProjectServer): RememberedSnapshot? =
      try {
        asWhole.remembered(server)
      } catch (_: LocalInputException) {
        null
      }

  /**
   * Has the layer 0 of [BaseSnapshot.toWarm] made, for a later time: the session has a server from
   * another snapshot now. Any thread may call it.
   */
  fun warm(
      client: PropelClient,
      order: SnapshotOrder,
      onProgress: (BuildProgress) -> Unit = {},
  ): WarmResult =
      layerZero.warm(client, order, onProgress).also {
        if (!it.alreadyWarm) client.coolSnapshot(it.snapshot.id)
      }

  /** The [known] snapshot, if a server can be restored from it. Has nothing built. */
  fun look(client: PropelClient, known: RememberedSnapshot): BaseSnapshot? {
    val base = lookup.find(client, known.idOrName)?.let(known::asBase) ?: return null
    val toWarm = base.toWarm ?: return base
    // Without checkpoints there will be no layer 1 on it.
    val isWarm = !client.features.takesCheckpoints || layerZero.find(client, toWarm) != null
    return if (isWarm) base.copy(toWarm = null) else base
  }

  /**
   * Which plugins of [recipe] are not in the snapshot of a server in dynamic mode, or null when it
   * takes more than what is here to tell.
   */
  fun split(recipe: PropelToml, metadata: ProjectMetadata, selection: ModeSelection): PluginSplit? =
      servers.remembered(recipe, metadata, selection)?.let {
        RecipeSynthesizer(it.jars, tuning).split(recipe, metadata)
      }

  /** Propel did not restore a server from it after all, so the next one has to be another. */
  fun markUnusable(base: BaseSnapshot) = lookup.markUnusable(base.snapshot.id)

  /**
   * Whether all that a server from [base] gets is still here. The jars from elsewhere are in the
   * cache, which may be deleted at any time.
   */
  fun isComplete(base: BaseSnapshot): Boolean =
      base.toInstall.all {
        it.jar.source !is PluginSource.Remote || cache.blobs.isSound(it.jar.file)
      }

  private companion object {
    const val NO_LAYER_ZERO =
        "the server that all projects share is not there yet, and follows in the background"
  }
}
