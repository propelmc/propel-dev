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
 * The project's Gradle build over the length of a session. Every round runs it once, and what that
 * run says about the build is what the whole round goes by: where the classes are can change with
 * any script, and a patch must never be compared against a directory that is no longer written to.
 */
internal class ProjectBuild(val projectDir: File, private val gradle: GradleBridge) {
  /** Looks at the build scripts again if one of [paths] is one, of whichever project. */
  fun changed(paths: Collection<String>) {
    val projects = gradle.siblings.map { it.dir } + projectDir
    val scripts = projects.flatMap(WatchRoots::buildFilesOf).map(FileWatcher::pathOf).toSet()
    if (paths.any(scripts::contains)) forget()
  }

  /** Has Gradle read every script again: its connection holds on to them as it evaluated them. */
  fun forget() = gradle.close()

  /** What the last build left behind, also that of another session. Runs nothing. */
  fun last(): ProjectMetadata? = gradle.lastMetadata()

  /** Compiles, with the sibling projects that the plugin needs. */
  fun compile(): MetadataResult = gradle.metadataFast()

  /** Makes the deployable jar as well. */
  fun pack(): MetadataResult = gradle.metadata()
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

  /** Finds every file, by the name it is pushed under. */
  fun files(): Map<String, Path> =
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
          recordedPackages = metadata.recordedPackages,
      )

  private companion object {
    const val RESOURCES = "resources"
  }
}
