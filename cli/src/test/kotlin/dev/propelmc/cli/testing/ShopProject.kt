package dev.propelmc.cli.testing

import com.google.gson.Gson
import dev.propelmc.cli.gradle.ProjectMetadata
import java.io.File

/** What Gradle says about the project that the tests of a session are about. */
internal fun shopMetadata(
    projectDir: File = File("."),
    classesDirs: List<File> = emptyList(),
    resourcesDir: File? = null,
    runtimeClasspath: List<File> = emptyList(),
) =
    ProjectMetadata(
        jarPath = "build/libs/shop-1.0.jar",
        paperApiVersion = "26.3",
        mainClass = "com.example.shop.Shop",
        pluginName = "Shop",
        projectDir = projectDir.path,
        version = "1.0",
        classesDirs = classesDirs.map { it.path },
        resourcesDir = resourcesDir?.path.orEmpty(),
        runtimeClasspath = runtimeClasspath.map { it.path },
    )

/** Leaves what Gradle writes about a build in [projectDir], for whoever goes by the last one. */
internal fun leaveBuild(projectDir: File, metadata: ProjectMetadata) {
  File(projectDir, "build/propel/metadata.json").run {
    parentFile.mkdirs()
    writeText(Gson().toJson(metadata))
  }
}
