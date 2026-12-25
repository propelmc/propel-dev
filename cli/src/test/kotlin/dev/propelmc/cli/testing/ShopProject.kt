package dev.propelmc.cli.testing

import com.google.gson.Gson
import dev.propelmc.cli.gradle.ProjectMetadata
import java.io.File

/** What Gradle says about the project that the tests of a session are about. */
internal fun shopMetadata(
    classesDirs: List<File> = emptyList(),
    resourcesDir: File? = null,
    runtimeClasspath: List<File> = emptyList(),
) =
    ProjectMetadata(
        jarPath = "build/libs/shop-1.0.jar",
        paperVersion = "26.3",
        mainClass = "com.example.shop.Shop",
        pluginName = "Shop",
        version = "1.0",
        classesDirs = classesDirs.map { it.path },
        resourcesDir = resourcesDir?.path.orEmpty(),
        runtimeClasspath = runtimeClasspath.map { it.path },
    )

/** Leaves what Gradle writes about a build in [projectDir], for whoever goes by the last one. */
internal fun leaveBuild(projectDir: File, metadata: ProjectMetadata) {
  val resources =
      File(metadata.resourcesDir.ifEmpty { File(projectDir, "build/resources/main").path })
  val written =
      mapOf(
          "jarPath" to metadata.jarPath,
          "version" to metadata.version,
          "serverApi" to "${metadata.paperVersion}-R0.1-SNAPSHOT",
          "classesDirs" to metadata.classesDirs,
          "resourcesDir" to resources.path,
          "runtimeClasspath" to metadata.runtimeClasspath,
      )
  val plugin =
      mapOf(
          "name" to metadata.pluginName,
          "main" to metadata.mainClass,
          "depend" to metadata.depend,
          "softdepend" to metadata.softdepend,
          "loadbefore" to metadata.loadbefore,
          "provides" to metadata.provides,
          "load" to if (metadata.startsEarly) "STARTUP" else "POSTWORLD",
      )
  // JSON is YAML, too.
  for ((file, content) in
      listOf(
          File(projectDir, "build/propel/metadata.json") to written,
          File(resources, "plugin.yml") to plugin,
      )) {
    file.parentFile.mkdirs()
    file.writeText(Gson().toJson(content))
  }
}
