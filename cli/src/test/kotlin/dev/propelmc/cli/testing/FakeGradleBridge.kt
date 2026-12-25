package dev.propelmc.cli.testing

import dev.propelmc.cli.gradle.GradleBridge
import dev.propelmc.cli.gradle.LocalLibraries
import dev.propelmc.cli.gradle.MetadataResult
import dev.propelmc.cli.gradle.ProjectMetadata
import dev.propelmc.cli.gradle.SiblingProject
import dev.propelmc.cli.ui.TerminalUI
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Test fake [GradleBridge] that records every invocation and returns scripted results without
 * spawning a Gradle daemon. Construct one in tests, set the `next*` fields to script the outcome,
 * then assert on [calls] for the sequence of method invocations.
 *
 * Methods that aren't overridden delegate to the real implementation, but tests should set scripted
 * values for everything they exercise so no real subprocess fires.
 */
class FakeGradleBridge(
    projectDir: File,
    ui: TerminalUI,
    var nextMetadata: ProjectMetadata? =
        ProjectMetadata(
            jarPath = "build/libs/test.jar",
            paperApiVersion = "1.21.4",
            mainClass = "com.example.TestPlugin",
            pluginName = "TestPlugin",
            projectDir = "/fake/project",
            version = "1.0.0",
        ),
    var nextMetadataFast: ProjectMetadata? = nextMetadata,
) : GradleBridge(projectDir, ui) {

  /**
   * Explicit override for [metadata]. When null, falls back to [nextMetadata] (non-null → Success,
   * null → PluginNotApplied). Set this directly to script [MetadataResult.TaskFailed].
   */
  var nextMetadataResult: MetadataResult? = null

  /** See [nextMetadataResult]. */
  var nextMetadataFastResult: MetadataResult? = null

  /** Ordered log of every method call, e.g. `["metadataFast", "metadata", "close"]`. */
  val calls: MutableList<String> = CopyOnWriteArrayList()

  /** Runs while the sources are compiled, as slow or as deaf to interrupts as a build is. */
  var duringBuild: () -> Unit = {}

  /** Whether the sources are right. If not, nothing gets any further than that. */
  @Volatile var compiles = true

  /** Runs while the jar is made, after the [metadata] task has compiled once more. */
  var duringPackaging: () -> Unit = {}

  /** Has the project in [dir] take part from here on, with everything in it as it is now. */
  fun joinedBy(dir: File, builtSince: Long = System.currentTimeMillis()) {
    siblings += SiblingProject(dir, builtSince)
  }

  /** Has the build use the jars in [dir] from here on, as they are now. */
  fun usesJarsIn(dir: File, builtSince: Long = System.currentTimeMillis()) {
    localLibraries += LocalLibraries(dir, builtSince)
  }

  override fun metadata(): MetadataResult {
    calls += "metadata"
    duringPackaging()
    return nextMetadataResult ?: deriveResult(nextMetadata)
  }

  override fun metadataFast(): MetadataResult {
    calls += "metadataFast"
    duringBuild()
    if (!compiles) return MetadataResult.TaskFailed(listOf(COMPILE_ERROR))
    return nextMetadataFastResult ?: deriveResult(nextMetadataFast)
  }

  private fun deriveResult(meta: ProjectMetadata?): MetadataResult =
      meta?.let { MetadataResult.Success(it) } ?: MetadataResult.PluginNotApplied

  override fun cancel() {
    calls += "cancel"
  }

  override fun doClose() {
    calls += "close"
    // no-op — never opened a real connection
  }

  companion object {
    /** What is wrong with the sources when they do not [compiles]. */
    const val COMPILE_ERROR = "src/main/java/Shop.java:1: ';' expected"
  }
}
