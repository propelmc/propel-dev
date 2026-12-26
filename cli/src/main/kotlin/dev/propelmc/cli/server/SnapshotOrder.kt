package dev.propelmc.cli.server

import dev.propelmc.cli.config.DevSpec
import dev.propelmc.cli.config.PropelToml
import dev.propelmc.cli.config.PropelTomlWriter
import dev.propelmc.cli.config.RecipeSynthesizer
import dev.propelmc.cli.config.ServerSource
import dev.propelmc.cli.propel.BuildProgress
import dev.propelmc.cli.propel.CreateSnapshotRequest
import dev.propelmc.cli.propel.PropelClient
import dev.propelmc.cli.propel.RequestBody
import dev.propelmc.cli.propel.Snapshot
import dev.propelmc.cli.propel.UploadedInputs
import dev.propelmc.cli.util.Platform
import java.nio.file.Path

/** What Propel is asked for, and the [blobs] that it has to have for it. */
internal class SnapshotOrder(
    private val request: CreateSnapshotRequest,
    private val blobs: List<LocalInputs.Named>,
    /** For whoever lists the snapshots: by its beginning, it is Propel Dev's. */
    private val name: String,
    /** The names of the plugins that start in it once, only to download what they need. */
    val downloading: List<String> = emptyList(),
) {
  /**
   * Another one for whatever can change about the snapshot on this side: the recipe, the lock and
   * the content of every file, which the companion and the agent are among.
   */
  val digest: String by lazy { digestOf(request) }

  /**
   * Has Propel build it. [onProgress] hears of each upload (phase [UPLOAD]) and of each step.
   * [isRefresh]: whether one without a test player is not good enough, if another try is to be had.
   */
  fun build(
      client: PropelClient,
      isRefresh: Boolean,
      onProgress: (BuildProgress) -> Unit,
  ): Snapshot {
    for (input in blobs) {
      if (client.hasBlob(input.blob.sha256)) continue
      val size = Platform.formatSize(input.blob.body.length)
      onProgress(BuildProgress(UPLOAD, "${input.name} ($size)"))
      client.uploadBlob(input.blob.sha256, input.blob.body)
    }
    val snapshot = client.createSnapshot(request.named(name), onProgress)
    if (!isRefresh || !snapshot.mayGetJoin) return snapshot
    return client.createSnapshot(request.named(name, force = true), onProgress)
  }

  companion object {
    /** The phase of an upload, beside the ones Propel reports. */
    const val UPLOAD = "upload"

    private const val NAME_CHARS = 16

    /**
     * For [recipe], which names the companion and the agent by where [RecipeSynthesizer] says that
     * they are. [provided] has whatever else is no file in the project, and [downloading] is as in
     * the order.
     */
    fun of(
        projectDir: Path,
        recipe: PropelToml,
        lock: String?,
        companion: ByteArray,
        agent: ByteArray,
        provided: Map<String, RequestBody> = emptyMap(),
        downloading: List<String> = emptyList(),
    ): SnapshotOrder {
      val embedded =
          mapOf(
              RecipeSynthesizer.COMPANION_JAR to RequestBody.of(companion),
              RecipeSynthesizer.AGENT_JAR to RequestBody.of(agent),
          )
      val local = LocalInputs(projectDir, embedded + provided).collect(recipe)
      val request =
          CreateSnapshotRequest(
              recipe = PropelTomlWriter.write(withoutOurs(recipe)),
              lock = lock,
              locked = false,
              origin = PropelToml.FILE_NAME,
              inputs = local.inputs,
          )
      return SnapshotOrder(request, local.blobs, nameOf(recipe, local.inputs), downloading)
    }

    /**
     * Propel takes a snapshot that it has only if the name is the same, too. So the name leaves out
     * the lock and the numbers that pin what comes out: the same server may come of the recipe
     * without them.
     */
    private fun nameOf(recipe: PropelToml, inputs: UploadedInputs): String {
      val source = recipe.server.source
      val unpinned =
          if (source is ServerSource.Managed) source.copy(build = null, loader = null) else source
      val server = recipe.server.copy(source = unpinned)
      val text = PropelTomlWriter.write(withoutOurs(recipe.copy(server = server)))
      return "dev-${digestOf(listOf(text, inputs)).take(NAME_CHARS)}"
    }

    /**
     * Without what only says something here, and what older ones refuse: up to 0.3.1 `[dev]`, and
     * up to 0.2.0 `if_missing`, which is about the data that a server has from the one before it.
     */
    private fun withoutOurs(recipe: PropelToml) =
        recipe.copy(dev = DevSpec(), files = recipe.files.map { it.copy(ifMissing = null) })
  }
}
