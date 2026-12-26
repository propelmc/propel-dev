package dev.propelmc.cli.server

import dev.propelmc.cli.config.Layering
import dev.propelmc.cli.config.RecipeSynthesizer
import dev.propelmc.cli.config.isIn
import dev.propelmc.cli.config.path
import dev.propelmc.cli.ipc.CompanionClient
import dev.propelmc.cli.ipc.CompanionClient.ConnectOutcome
import dev.propelmc.cli.ipc.CompanionEndpoint
import dev.propelmc.cli.ipc.InstallPluginsRequest
import dev.propelmc.cli.ipc.TransferResult
import dev.propelmc.cli.ipc.newRequestId
import dev.propelmc.cli.propel.Blob
import dev.propelmc.cli.propel.BuildProgress
import dev.propelmc.cli.propel.Checkpoint
import dev.propelmc.cli.propel.Features
import dev.propelmc.cli.propel.Instance
import dev.propelmc.cli.propel.PropelApiException
import dev.propelmc.cli.propel.PropelClient
import dev.propelmc.cli.propel.PropelException
import dev.propelmc.cli.propel.Snapshot
import dev.propelmc.cli.propel.SpawnRequest
import dev.propelmc.cli.sync.BundleWriter
import dev.propelmc.cli.util.rethrowInterrupt
import java.io.IOException
import java.io.OutputStream
import java.nio.file.Path

/**
 * The project's own layer could not be made, which says nothing about a server that starts with the
 * plugins. [reason] is for the user.
 */
internal class LayerException(
    val reason: String,
    cause: Throwable? = null,
    /** Whether the plugins are to blame, so that the next session need not try them either. */
    val isLasting: Boolean = false,
) : IOException(reason, cause)

/** The server that a snapshot is made in, where one is, and how long to wait for what. */
internal class Builder(
    /** A name that nobody else's server has. One that goes by it is ended first. */
    val name: String,
    /**
     * Whether another server may be in the way that the caller could end. Then this one waits for
     * no room, and leaves it to the caller when there is none.
     */
    val isBeside: Boolean,
    val capacityMs: Long,
    val readyMs: Long,
    val connectMs: Long,
    /** For the plugins to arrive, and for all of them to load. */
    val installMs: Long,
    /** Hears of each snapshot that Propel has in memory for this, whatever comes of it. */
    val onLoaded: (snapshot: String) -> Unit = {},
    /**
     * Whether something has changed since the project's last server. Then more changes may follow,
     * and with both layers there they take seconds.
     */
    val isForChange: Boolean = false,
    /**
     * Called before Propel is to make anything: with the layer 0 that is needed, so that whoever is
     * at work on that one is waited for, or with null. Anybody else at work is to end.
     */
    val makeWay: (layerZero: SnapshotOrder?) -> Unit = {},
    /**
     * Hears that the snapshot is about to be made in layers, before anybody waits for that. No
     * later change of the files [leftOut] takes another one, as they go to each server.
     */
    val onLayers: (leftOut: List<Path>) -> Unit = {},
)

/** [successor] is the live server that [base] was made in, if one had to be. */
internal class Prepared(val base: BaseSnapshot, val successor: Instance? = null)

/** Which of Propel's snapshots a server can be restored from. */
internal class SnapshotLookup {
  /** Those that Propel called usable, and then did not restore. */
  private val unusable = mutableSetOf<String>()

  fun markUnusable(id: String) = synchronized(unusable) { unusable += id }

  fun find(client: PropelClient, idOrName: String): Snapshot? =
      client.getSnapshot(idOrName)?.takeIf {
        it.eligible && synchronized(unusable) { it.id !in unusable }
      }
}

/**
 * Makes the base snapshot in two layers:
 * - **Layer 0** is a server with the companion and nothing else that runs. Propel builds it once
 *   for all projects with the same server, which is the one time that Paper starts, or the two
 *   times where a plugin has to download something first.
 * - **Layer 1** is a server from layer 0 in which the companion has loaded the project's other
 *   plugins, as a checkpoint. A project without any does without.
 *
 * What waits for its data is in neither and comes to each server with the project's own plugin
 * ([BaseSnapshot.toInstall]), so a new build of such a plugin changes no snapshot.
 *
 * The server that became layer 1 goes on, as one that was restored from it. It is the caller's to
 * use or to end.
 */
internal class LayeredSnapshotPreparer(
    private val projectDir: Path,
    private val layerZero: LayerZero,
    private val lookup: SnapshotLookup,
    /**
     * Whether to have layer 0 made as well for a project that takes a layer 1 on it, also where
     * that is not [for a change][Builder.isForChange].
     */
    private val alwaysMakesBoth: Boolean,
) {
  /**
   * What [layers] come to: the [order] for layer 0, and what goes into layer 1. Throws a
   * [LocalInputException] when a file that the recipe names cannot be used.
   */
  inner class Work(val layers: Layering.Layers, lock: String?) {
    val order = layerZero.order(layers.server, lock, layers.downloading)

    private val inputs = LocalInputs(projectDir)

    init {
      // They are in neither layer, but when a server gets them, the one before it is gone.
      layers.waiting.forEach { inputs.pathOf(it.jar) }
      layers.lateFiles.forEach { inputs.pathOf(it) }
    }

    /** By where it goes in the bundle: the plugins in their order, then the files. */
    val content: Map<String, Blob> =
        layers.staying.associate {
          "${InstallPluginsRequest.NOW}/${it.fileName}" to inputs.jarOf(it)
        } +
            layers.files
                .associate { "${InstallPluginsRequest.FILES}/${it.path}" to inputs.fileOf(it) }
                .toSortedMap()

    /** As of a [Builder.onLayers]. A plugin that has to download is in layer 0, with its files. */
    val leftOut: List<Path> =
        layers.waiting
            .filter { it.jar.descriptor.name !in order.downloading }
            .map { inputs.pathOf(it.jar) } +
            layers.lateFiles
                .filter { file -> order.downloading.none { file.isIn("plugins/$it") } }
                .map(inputs::pathOf)

    /** Whether there is a layer 1. If not, layer 0 is the snapshot. */
    val hasUpperLayer = content.isNotEmpty()

    /** Another one for whatever is another in either layer. */
    val digest = digestOf(listOf(order.digest, described()))

    private fun described() = content.map { (path, blob) -> "$path ${blob.sha256}" }

    /**
     * The snapshot for the project, by its id or its name. A name says all that layer 1 is made of,
     * so that whoever finds it needs to know nothing else. [bare] is the id of layer 0.
     */
    fun nameOn(bare: String): String =
        if (hasUpperLayer) PREFIX + digestOf(listOf(bare, described())).take(NAME_CHARS) else bare
  }

  /** The snapshot that an earlier [prepare] may have made, or null when layer 0 is not known. */
  fun remembered(work: Work): RememberedSnapshot? =
      layerZero.remembered(work.order)?.let {
        val name = work.nameOn(it)
        RememberedSnapshot(
            digestOf(listOf(work.digest, name)),
            name,
            work.layers.devWorld,
            work.layers.waiting,
            work.order.downloading.toSet(),
        )
      }

  /**
   * Makes the one that is not there as [remembered]. Throws a [LayerException] when layer 1 cannot
   * be made, at once and before any server starts when the runtime takes no checkpoints (a gVisor
   * one: its [Features] say so). What is wrong with layer 0, with the connection to Propel or with
   * the room there would be wrong with any other snapshot too.
   *
   * Null when neither layer is there, and it is not to make both: each takes a server of its own,
   * and a snapshot of that.
   *
   * [onProgress] hears of each upload, of each step of a build, and then of the plugins and the
   * checkpoint.
   */
  fun prepare(
      client: PropelClient,
      work: Work,
      builder: Builder,
      onProgress: (BuildProgress) -> Unit = {},
  ): Prepared? {
    val makesBoth = alwaysMakesBoth || builder.isForChange
    if (work.hasUpperLayer && !client.features.takesCheckpoints) {
      throw LayerException(NO_CHECKPOINTS)
    }
    builder.onLayers(work.leftOut)
    builder.makeWay(work.order)
    if (!work.hasUpperLayer) {
      return Prepared(work.base(layerZero.build(client, work.order, onProgress)))
    }
    val known = layerZero.find(client, work.order)
    if (known == null) return if (makesBoth) addToNew(client, work, builder, onProgress) else null
    return try {
      add(client, work, known, builder, onProgress)
    } catch (e: PropelApiException) {
      // Only layer 0 itself is none of the project's plugins' fault.
      if (!e.isSnapshotUnusable) throw refusal(e)
      layerZero.markUnusable(work.order, known)
      if (makesBoth) addToNew(client, work, builder, onProgress) else null
    }
  }

  /** Has layer 0 made, and layer 1 on it. */
  private fun addToNew(
      client: PropelClient,
      work: Work,
      builder: Builder,
      onProgress: (BuildProgress) -> Unit,
  ): Prepared {
    val bare = layerZero.build(client, work.order, onProgress)
    builder.onLoaded(bare.id)
    // Another session may have had layer 0 built before, and made this one's layer 1 on it.
    lookup.find(client, work.nameOn(bare.id))?.let {
      return Prepared(work.base(it.copy(cached = true)).copy(isRemembered = true))
    }
    return try {
      add(client, work, bare, builder, onProgress)
    } catch (e: PropelApiException) {
      throw refusal(e)
    }
  }

  private fun Work.base(snapshot: Snapshot) =
      BaseSnapshot(
          snapshot,
          layers.devWorld,
          isLayered = true,
          toInstall = layers.waiting,
          downloaded = order.downloading.toSet(),
      )

  /** What Propel's refusal to start or keep the builder comes to. */
  private fun refusal(e: PropelApiException): IOException =
      if (e.isCapacityExhausted) e else LayerException(e.message.orEmpty(), e)

  // ── Layer 1 ─────────────────────────────────────────────────────────

  /** A [PropelApiException] is about the server's start, and anything else a [LayerException]. */
  private fun add(
      client: PropelClient,
      work: Work,
      bare: Snapshot,
      builder: Builder,
      onProgress: (BuildProgress) -> Unit,
  ): Prepared {
    var taken: Checkpoint? = null
    try {
      client.killInstance(builder.name)
      builder.onLoaded(bare.id)
      // It ends up in the memory of the snapshot, so it is good for this one server alone.
      val token = ServerMetadata.newToken()
      val instance = start(client, bare, builder, token)
      onProgress(BuildProgress(LOADING, work.layers.staying.joinToString { it.descriptor.name }))
      try {
        install(instance, token, work, builder)
      } catch (e: LayerException) {
        // Throws when Propel is gone, and the server with it. Then the plugins are not to blame.
        client.getInstance(instance.id)
        throw e
      }
      onProgress(BuildProgress(CHECKPOINT, "taking the snapshot"))
      taken = checkpoint(client, instance, work.nameOn(bare.id), builder)
      return Prepared(work.base(taken.snapshot), taken.instance)
    } finally {
      if (taken == null) end(client, builder)
    }
  }

  private fun start(client: PropelClient, bare: Snapshot, builder: Builder, token: String) =
      client.spawnInstance(
          SpawnRequest(
              snapshot = bare.id,
              name = builder.name,
              metadata = ServerMetadata.of(token, devWorld = null),
              timeoutMs = builder.readyMs,
              waitCapacityMs = if (builder.isBeside) 0 else builder.capacityMs,
              replace = true,
          )
      )

  private fun checkpoint(client: PropelClient, server: Instance, name: String, builder: Builder) =
      try {
        client.checkpointInstance(server.id, name, builder.readyMs)
      } catch (e: PropelApiException) {
        if (e.isCapacityExhausted) throw e
        throw LayerException("Propel took no checkpoint of the plugins: ${e.message}", e)
      }

  /** Also when the spawn was broken off, after which nobody knows its id. */
  private fun end(client: PropelClient, builder: Builder) {
    try {
      client.killInstance(builder.name)
    } catch (_: PropelException) {
      // The session ends whatever has this name before it starts another, and once more at its end.
    }
  }

  private fun install(instance: Instance, token: String, work: Work, builder: Builder) {
    val jars = work.layers.staying.map { it.fileName }
    val request = InstallPluginsRequest(newRequestId(), loadNow = jars)
    val result =
        try {
          connect(instance, token, builder).use { companion ->
            companion.installPlugins(request, builder.installMs) { write(work.content, it) }
          }
        } catch (e: IOException) {
          e.rethrowInterrupt()
          throw e as? LayerException ?: LayerException(e.message ?: e.javaClass.simpleName, e)
        }
    throw when (result) {
      is TransferResult.Ok -> return
      is TransferResult.Failed -> LayerException(result.message, isLasting = true)
      TransferResult.TimedOut -> LayerException("the plugins took too long to load")
      TransferResult.ServerExited -> LayerException("the server stopped as it loaded the plugins")
    }
  }

  private fun connect(instance: Instance, token: String, builder: Builder): CompanionClient {
    val address =
        instance.forwarded(RecipeSynthesizer.COMPANION_PORT)
            ?: throw LayerException("Propel does not forward the companion's port")
    val endpoint = CompanionEndpoint(address.host, address.port, token)
    val companion = CompanionClient({ endpoint })
    val outcome = companion.connect(builder.connectMs)
    val isReady =
        outcome == ConnectOutcome.Connected && companion.awaitServerReady(builder.connectMs)
    if (isReady) return companion
    companion.close()
    throw LayerException(
        (outcome as? ConnectOutcome.Incompatible)?.message ?: "the companion does not answer"
    )
  }

  private fun write(content: Map<String, Blob>, out: OutputStream) {
    val bundle = BundleWriter(out)
    for ((path, blob) in content) {
      // The snapshot's name says what is in it, and somebody may write this file right now.
      if (!blob.readChecked { bundle.file(path, it) }) {
        throw LayerException("${path.substringAfter('/')} changed while it was sent")
      }
    }
    bundle.finish()
  }

  companion object {
    /** The phases that follow those of Propel's build. */
    const val LOADING = "plugins"

    /** Why a runtime without [Features.CHECKPOINT] has every server built as a whole. */
    const val NO_CHECKPOINTS = "this Propel runtime takes no checkpoints"
    const val CHECKPOINT = "checkpoint"

    private const val PREFIX = "dev-l1-"
    private const val NAME_CHARS = 16
  }
}
