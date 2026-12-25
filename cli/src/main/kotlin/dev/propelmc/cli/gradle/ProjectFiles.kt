package dev.propelmc.cli.gradle

import java.io.File

/** What a directory is to Propel Dev, by its files alone and without a build. */
internal object ProjectFiles {
  private val SETTINGS = listOf("settings.gradle.kts", "settings.gradle")
  private val DESCRIPTORS =
      listOf("paper-plugin.yml", "plugin.yml").map { "src/main/resources/$it" }
  private val NO_PROJECTS = setOf("build", "src", "node_modules")
  private const val MAX_DEPTH = 4
  private const val MAX_NAMED = 3

  /**
   * Whether [directory] has a script of Gradle's, or is below one with the settings of a build. A
   * project in it needs no script of its own, or one of another name.
   */
  fun isGradleProject(directory: File): Boolean =
      directory.listFiles().orEmpty().any {
        it.name.endsWith(".gradle.kts") || it.extension == "gradle"
      } ||
          generateSequence(directory.absoluteFile.normalize()) { it.parentFile }
              .any { above -> SETTINGS.any { File(above, it).isFile } }

  /** Whether [directory] has the descriptor of a plugin, where most have it. */
  fun hasPlugin(directory: File): Boolean = DESCRIPTORS.any { File(directory, it).isFile }

  /** The directories below [directory] that have a plugin. */
  fun pluginsBelow(directory: File): List<File> =
      directory
          .walkTopDown()
          .maxDepth(MAX_DEPTH)
          .onEnter { it == directory || it.name !in NO_PROJECTS && !it.name.startsWith(".") }
          .filter { it != directory && it.isDirectory && hasPlugin(it) }
          .sorted()
          .toList()

  /** What to do about [directory], where there is no plugin to start. */
  fun wayOut(directory: File): List<String> {
    val below = pluginsBelow(directory).map { it.relativeTo(directory).invariantSeparatorsPath }
    return if (below.isEmpty()) {
      listOf(
          "A plugin needs a build with Gradle's java or Kotlin JVM plugin, and a " +
              "src/main/resources/plugin.yml",
          "'propel dev new' makes a project that has both",
      )
    } else below.take(MAX_NAMED).map { "There is one in $it: run this again after 'cd $it'" }
  }
}
