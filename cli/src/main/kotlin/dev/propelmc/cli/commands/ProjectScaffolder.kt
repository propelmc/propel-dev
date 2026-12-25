package dev.propelmc.cli.commands

import dev.propelmc.cli.config.PropelToml
import dev.propelmc.cli.config.ServerSource
import java.io.File

/** What `propel dev new` was told about the new project. */
internal data class ProjectSpec(
    val dir: File,
    /** The Gradle project's name, a slug. */
    val name: String,
    val displayName: String,
    val className: String,
    val packageName: String,
    val author: String,
    val paper: ServerSource.Managed,
    val kotlin: Boolean,
    val eula: Boolean,
    /** Whether it gets what tests it without anybody there: the workflow and `AGENTS.md`. */
    val ci: Boolean = true,
) {
  /** The plugin's command. The server's own keep their names, or are gone if they don't. */
  val command = if (name in ServerCommands.ALL) "$name-plugin" else name

  /** The repository that the project is to be a part of: GitHub looks for workflows at its top. */
  val repository =
      generateSequence(dir.absoluteFile.parentFile, File::getParentFile).find {
        File(it, ".git").exists()
      }
}

/** Writes a new project, or nothing: whatever stops it half-way, the directory is removed again. */
internal class ProjectScaffolder(
    private val installWrapper: (File) -> Unit = GradleWrapper::install
) {

  fun scaffold(spec: ProjectSpec) {
    check(!spec.dir.exists()) { "${spec.dir} already exists" }
    // Ctrl+C ends the JVM without unwinding the stack.
    val rollback = Thread({ spec.dir.deleteRecursively() }, "create-rollback")
    Runtime.getRuntime().addShutdownHook(rollback)
    var completed = false
    try {
      files(spec).forEach { (path, content) ->
        val file = File(spec.dir, path)
        file.parentFile.mkdirs()
        file.writeText(content)
      }
      installWrapper(spec.dir)
      completed = true
    } finally {
      if (!completed) spec.dir.deleteRecursively()
      try {
        Runtime.getRuntime().removeShutdownHook(rollback)
      } catch (_: IllegalStateException) {
        // Already shutting down: the hook is running.
      }
    }
  }

  private fun files(spec: ProjectSpec): Map<String, String> {
    val language = if (spec.kotlin) "kotlin" else "java"
    val extension = if (spec.kotlin) "kt" else "java"
    val packagePath = spec.packageName.replace('.', '/')
    return buildMap {
      put("build.gradle.kts", ProjectTemplates.buildGradle(spec))
      put("settings.gradle.kts", ProjectTemplates.settingsGradle(spec.name))
      put(PropelToml.FILE_NAME, StarterRecipe.text(spec.paper, spec.eula))
      put(".gitignore", ProjectTemplates.GITIGNORE)
      put("README.md", ProjectTexts.readme(spec))
      if (spec.ci) {
        if (spec.repository == null) {
          put(".github/workflows/test.yml", ProjectTexts.workflow(spec))
        }
        put("AGENTS.md", ProjectTexts.agents(spec))
      }
      put("src/main/resources/plugin.yml", ProjectTemplates.pluginYml(spec))
      put("src/main/resources/config.yml", "# ${spec.displayName} configuration\n")
      put(
          "src/main/$language/$packagePath/${spec.className}.$extension",
          ProjectTemplates.mainClass(spec),
      )
      ProjectTemplates.testClass(spec)?.let {
        put("src/test/$language/$packagePath/${spec.className}Test.$extension", it)
      }
    }
  }
}

/** The Gradle wrapper this CLI itself is built with, which it carries as resources. */
internal object GradleWrapper {
  /** The jar travels as `.bin`: the shadow jar would unpack a `.jar`. */
  private val FILES =
      mapOf(
          "gradlew" to "gradlew",
          "gradlew.bat" to "gradlew.bat",
          "gradle-wrapper.bin" to "gradle/wrapper/gradle-wrapper.jar",
          "gradle-wrapper.properties" to "gradle/wrapper/gradle-wrapper.properties",
      )

  fun install(projectDir: File) {
    for ((resource, path) in FILES) {
      val target = File(projectDir, path)
      target.parentFile.mkdirs()
      val source =
          checkNotNull(javaClass.getResourceAsStream("/gradle-wrapper/$resource")) {
            "this build of propel-dev lacks $resource"
          }
      source.use { input -> target.outputStream().use { input.copyTo(it) } }
    }
    File(projectDir, "gradlew").setExecutable(true)
  }
}
