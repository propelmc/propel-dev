package dev.propelmc.cli.server

import dev.propelmc.cli.config.DevWorld
import dev.propelmc.cli.config.ModeSelection
import dev.propelmc.cli.config.ProjectJars
import dev.propelmc.cli.config.PropelToml
import dev.propelmc.cli.config.PropelTomlWriter
import dev.propelmc.cli.config.RecipeSynthesizer
import dev.propelmc.cli.config.ReloadMode
import dev.propelmc.cli.gradle.ProjectMetadata
import dev.propelmc.cli.propel.BuildProgress
import dev.propelmc.cli.propel.CreateSnapshotRequest
import dev.propelmc.cli.propel.PropelClient
import dev.propelmc.cli.propel.Snapshot
import dev.propelmc.cli.util.Platform
import java.nio.file.Files
import java.nio.file.Path

/** The snapshot every server of a session is restored from, and the world it plays in. */
internal data class BaseSnapshot(val snapshot: Snapshot, val devWorld: DevWorld?)

/**
 * Has Propel build the base snapshot: the project's server with the companion and the agent in it.
 * Propel knows a request it has seen before, so this costs next to nothing when nothing changed.
 *
 * The project's `propel.lock` is honoured as `propel build` would, but never written: the recipe
 * that is built here is not the project's own.
 */
internal class BaseSnapshotPreparer(
    private val projectDir: Path,
    private val client: PropelClient,
    private val embedded: EmbeddedJars = EmbeddedJars.load(),
) {
  private val synthesizer = RecipeSynthesizer(ProjectJars(projectDir.toFile()))

  /** [onProgress] hears of each upload (phase [UPLOAD]) and then of each step of the build. */
  fun prepare(
      recipe: PropelToml,
      metadata: ProjectMetadata,
      selection: ModeSelection,
      onProgress: (BuildProgress) -> Unit = {},
  ): BaseSnapshot {
    val synthesized = synthesizer.synthesize(recipe, metadata, selection)
    val provided =
        mapOf(
            RecipeSynthesizer.COMPANION_JAR to companion(metadata, selection),
            RecipeSynthesizer.AGENT_JAR to embedded.agent,
        )
    val local = LocalInputs(projectDir, provided).collect(synthesized.recipe)
    for (input in local.blobs) {
      if (client.hasBlob(input.blob.sha256)) continue
      val size = Platform.formatSize(input.blob.body.length)
      onProgress(BuildProgress(UPLOAD, "${input.name} ($size)"))
      client.uploadBlob(input.blob.sha256, input.blob.body)
    }
    val request =
        CreateSnapshotRequest(
            recipe = PropelTomlWriter.write(synthesized.recipe),
            lock = readLock(),
            locked = false,
            origin = PropelToml.FILE_NAME,
            inputs = local.inputs,
        )
    return BaseSnapshot(client.createSnapshot(request, onProgress), synthesized.devWorld)
  }

  /**
   * The plugin's dependencies become the companion's, so that Paper enables them first. Only as
   * `softdepend`: with a `depend` that isn't there, Paper would refuse to load the companion, and
   * nobody would be left to say which plugin is missing. The companion does, when it loads the
   * developer's plugin.
   */
  private fun companion(metadata: ProjectMetadata, selection: ModeSelection): ByteArray {
    if (selection.mode != ReloadMode.DYNAMIC) return embedded.companion
    return CompanionJarRewriter.rewrite(
        embedded.companion,
        depend = emptyList(),
        softdepend = (metadata.depend + metadata.softdepend).distinct(),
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
  }
}
