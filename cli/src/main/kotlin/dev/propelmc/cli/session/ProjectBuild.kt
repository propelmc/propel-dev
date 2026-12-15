package dev.propelmc.cli.session

import dev.propelmc.cli.gradle.GradleBridge
import dev.propelmc.cli.gradle.MetadataResult
import dev.propelmc.cli.gradle.ProjectMetadata
import dev.propelmc.cli.ipc.LoadRequest
import dev.propelmc.cli.ipc.newRequestId
import dev.propelmc.cli.sync.StateSync
import dev.propelmc.cli.watch.FileWatcher
import dev.propelmc.cli.watch.WatchRoots
import java.io.File
import java.nio.file.Path

/**
 * The project's Gradle build over the length of a session. It keeps the one copy of the fast
 * metadata that everybody uses: with two, a patch could be compared against a directory that the
 * build no longer writes to.
 */
internal class ProjectBuild(val projectDir: File, val gradle: GradleBridge) {
  private var known: ProjectMetadata? = null

  /** Forgets what [paths] may have changed about the build itself. */
  fun changed(paths: Collection<String>) {
    if (paths.any { it in buildFiles }) {
      // The connection holds on to the scripts as it evaluated them.
      gradle.close()
      known = null
    }
    // A resource may be the plugin.yml, which names the plugin and what it depends on.
    if (paths.any { path -> SOURCES.none(path::endsWith) }) known = null
  }

  /** Forgets everything, so that the next build finds out again. */
  fun refresh() {
    known = null
  }

  /** Where the build puts what. Runs it when that is not known, and only then. */
  fun metadata(): MetadataResult =
      known?.let { MetadataResult.Success(it) }
          ?: gradle.metadataFast().also { known = it.metadataOrNull }

  /** Compiles in any case. */
  fun compiled(): MetadataResult =
      if (known == null || gradle.compileOnly()) metadata() else MetadataResult.TaskFailed

  /** Builds the deployable jar as well. */
  fun packaged(): MetadataResult = gradle.metadata()

  private val buildFiles =
      WatchRoots.BUILD_FILES.mapTo(mutableSetOf()) { pathOf(File(projectDir, it)) }

  companion object {
    private val SOURCES = listOf(".java", ".kt")

    /** [file] as the watcher reports it. */
    fun pathOf(file: File): String = FileWatcher.normalizePath(file.absoluteFile.normalize().path)
  }
}

/**
 * What a server needs to load a build: the class directories, the resources and the libraries,
 * exactly as the compiler left them. Not the jar, which costs time to make, and whose classes
 * differ from these where Shadow relocates a library.
 */
internal class BuildFiles(private val metadata: ProjectMetadata) {
  private val classes =
      metadata.effectiveClassesDirs.withIndex().associate { (i, dir) -> "classes/$i" to File(dir) }
  private val libraries =
      metadata.runtimeClasspath
          .map(::File)
          .filter { it.exists() }
          .withIndex()
          .associate { (i, file) -> "libs/$i-${file.name}" to file }

  /** Every file, by the name it is pushed under. */
  val files: Map<String, Path>
    get() =
        (classes + (RESOURCES to File(metadata.resourcesDir)) + libraries)
            .filterValues { it.path.isNotEmpty() }
            .flatMap { (name, root) ->
              root
                  .walkTopDown()
                  .filter { it.isFile }
                  .map { file ->
                    val below = file.relativeTo(root).invariantSeparatorsPath
                    (if (below.isEmpty()) name else "$name/$below") to file.toPath()
                  }
            }
            .toMap()

  fun loadRequest() =
      LoadRequest(
          requestId = newRequestId(),
          // Never sent, as nothing is read from it. It is what the plugin's getFile() answers.
          jarPath = StateSync.guestBuildPath("plugin.jar"),
          pluginName = metadata.pluginName,
          classesDirs = classes.keys.map(StateSync::guestBuildPath),
          resourcesDir = StateSync.guestBuildPath(RESOURCES),
          runtimeClasspath = libraries.keys.map(StateSync::guestBuildPath),
      )

  private companion object {
    const val RESOURCES = "resources"
  }
}
