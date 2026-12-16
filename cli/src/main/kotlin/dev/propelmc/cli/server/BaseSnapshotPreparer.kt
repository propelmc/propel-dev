package dev.propelmc.cli.server

import com.google.gson.Gson
import dev.propelmc.cli.config.DevWorld
import dev.propelmc.cli.config.ModeSelection
import dev.propelmc.cli.config.PluginDescriptors
import dev.propelmc.cli.config.PluginSource
import dev.propelmc.cli.config.ProjectJars
import dev.propelmc.cli.config.PropelToml
import dev.propelmc.cli.config.PropelTomlWriter
import dev.propelmc.cli.config.RecipeSynthesizer
import dev.propelmc.cli.config.ReloadMode
import dev.propelmc.cli.config.RemoteJar
import dev.propelmc.cli.config.SnapshotTuning
import dev.propelmc.cli.config.SynthesizedRecipe
import dev.propelmc.cli.gradle.ProjectMetadata
import dev.propelmc.cli.propel.Blob
import dev.propelmc.cli.propel.BuildProgress
import dev.propelmc.cli.propel.CreateSnapshotRequest
import dev.propelmc.cli.propel.PropelClient
import dev.propelmc.cli.propel.RequestBody
import dev.propelmc.cli.propel.Snapshot
import dev.propelmc.cli.util.Platform
import java.nio.file.Files
import java.nio.file.Path

/** The snapshot every server of a session is restored from, and the world it plays in. */
internal data class BaseSnapshot(
    val snapshot: Snapshot,
    val devWorld: DevWorld?,
    /** Whether Propel was not asked to build it just now, so that it may be gone any moment. */
    val isRemembered: Boolean = false,
)

/**
 * Has Propel build the base snapshot: the project's server with the companion and the agent in it.
 * Propel knows a request it has seen before, so this costs next to nothing when nothing changed.
 *
 * The project's `propel.lock` is honoured as `propel build` would, but never written: the recipe
 * that is built here is not the project's own.
 */
internal class BaseSnapshotPreparer(
    private val projectDir: Path,
    private val embedded: EmbeddedJars,
    private val cache: DevCache,
    private val tuning: SnapshotTuning = SnapshotTuning.ofThisMachine(),
) {
  private val remoteJars = RemoteJars(cache)
  private val descriptors = PluginDescriptors()

  /**
   * [onProgress] hears of a look into the plugins, of each upload (phase [UPLOAD]) and then of each
   * step of the build.
   */
  fun prepare(
      client: PropelClient,
      recipe: PropelToml,
      metadata: ProjectMetadata,
      selection: ModeSelection,
      onProgress: (BuildProgress) -> Unit = {},
  ): BaseSnapshot {
    val lock = readLock()
    val remote =
        if (RecipeSynthesizer.looksIntoJars(recipe, selection)) {
          if (recipe.plugins.any { it is PluginSource.Remote }) {
            onProgress(BuildProgress(RESOLVE, "looking into the plugins"))
          }
          remoteJars.get(client, recipe, lock)
        } else null
    val order = order(recipe, metadata, selection, remote.orEmpty(), lock)
    for (input in order.blobs) {
      if (client.hasBlob(input.blob.sha256)) continue
      val size = Platform.formatSize(input.blob.body.length)
      onProgress(BuildProgress(UPLOAD, "${input.name} ($size)"))
      client.uploadBlob(input.blob.sha256, input.blob.body)
    }
    val snapshot = client.createSnapshot(order.request, onProgress)
    // Natively there is another one for each build, which nobody looks for before it is made.
    if (selection.mode == ReloadMode.DYNAMIC) cache.snapshotIds.remember(order.digest, snapshot.id)
    return BaseSnapshot(snapshot, order.devWorld)
  }

  /** What [prepare] came to at another time: the [snapshot] of the request with this [digest]. */
  data class Remembered(val digest: String, val snapshot: String, val devWorld: DevWorld?)

  /**
   * The snapshot that [prepare] is likely to come to, or null when it may have to be built. Asks
   * nobody, Propel included, so whoever wants to use it has to ask whether it is still there.
   */
  fun remembered(
      recipe: PropelToml,
      metadata: ProjectMetadata,
      selection: ModeSelection,
  ): Remembered? {
    if (selection.mode == ReloadMode.NATIVE) return null
    val lock = readLock()
    val remote =
        if (RecipeSynthesizer.looksIntoJars(recipe, selection)) {
          remoteJars.remembered(recipe, lock) ?: return null
        } else emptyMap()
    val order = order(recipe, metadata, selection, remote, lock)
    return cache.snapshotIds.find(order.digest)?.let {
      Remembered(order.digest, it, order.devWorld)
    }
  }

  /** What Propel is asked for, and the [blobs] that it has to have for it. */
  private class Order(
      val request: CreateSnapshotRequest,
      val blobs: List<LocalInputs.Named>,
      val devWorld: DevWorld?,
  ) {
    /**
     * Another one for whatever can change about the snapshot on this side: the recipe, the lock and
     * the content of every file, which the companion and the agent are among.
     */
    val digest: String by lazy { Blob.of(Gson().toJson(request).toByteArray()).sha256 }
  }

  private fun order(
      recipe: PropelToml,
      metadata: ProjectMetadata,
      selection: ModeSelection,
      remote: Map<PluginSource.Remote, RemoteJar>,
      lock: String?,
  ): Order {
    val jars = ProjectJars(projectDir.toFile(), remote, descriptors)
    val synthesized = RecipeSynthesizer(jars, tuning).synthesize(recipe, metadata, selection)
    val provided =
        mapOf(
            RecipeSynthesizer.COMPANION_JAR to RequestBody.of(companion(metadata)),
            RecipeSynthesizer.AGENT_JAR to RequestBody.of(embedded.agent),
        ) + waiting(synthesized)
    val local = LocalInputs(projectDir, provided).collect(synthesized.recipe)
    val request =
        CreateSnapshotRequest(
            recipe = PropelTomlWriter.write(synthesized.recipe),
            lock = lock,
            locked = false,
            origin = PropelToml.FILE_NAME,
            inputs = local.inputs,
        )
    return Order(request, local.blobs, synthesized.devWorld)
  }

  /** A plugin that waits, as the companion's `Dependencies.Waiting` reads it. */
  private class Waiting(val name: String, val jar: String, val provides: List<String>)

  /**
   * The jars of the plugins that wait, but for the project's own ones, and the list of them all.
   */
  private fun waiting(synthesized: SynthesizedRecipe): Map<String, RequestBody> {
    if (!synthesized.listsWaiting) return emptyMap()
    val list =
        synthesized.waiting.map { Waiting(it.descriptor.name, it.fileName, it.descriptor.provides) }
    return synthesized.waiting
        .filter { it.source is PluginSource.Remote }
        .associate { RecipeSynthesizer.sourceOf(it) to RequestBody.of(it.file) } +
        (RecipeSynthesizer.WAITING_LIST to RequestBody.of(Gson().toJson(list).toByteArray()))
  }

  /**
   * The plugin's dependencies become the companion's, so that Paper loads them first, and the
   * companion knows whose data to look after. Only as `softdepend`: with a `depend` that isn't
   * there, Paper would refuse to load the companion, and nobody would be left to say which plugin
   * is missing. The companion does, when it loads the developer's plugin.
   */
  private fun companion(metadata: ProjectMetadata): ByteArray {
    if (metadata.buildsOn.isEmpty()) return embedded.companion
    return CompanionJarRewriter.rewrite(
        embedded.companion,
        depend = emptyList(),
        softdepend = metadata.buildsOn,
    )
  }

  private fun readLock(): String? {
    val lock = projectDir.resolve(LOCK_FILE)
    return if (Files.isRegularFile(lock)) Files.readString(lock) else null
  }

  companion object {
    const val LOCK_FILE = "propel.lock"

    /** The phase of an upload, beside the ones Propel reports. */
    const val UPLOAD = "upload"

    /** Propel's own name for the phase in which it finds and downloads what a recipe names. */
    private const val RESOLVE = "resolve"
  }
}
