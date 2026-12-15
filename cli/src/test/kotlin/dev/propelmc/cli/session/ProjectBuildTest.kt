package dev.propelmc.cli.session

import dev.propelmc.cli.gradle.MetadataResult
import dev.propelmc.cli.gradle.ProjectMetadata
import dev.propelmc.cli.testing.FakeGradleBridge
import dev.propelmc.cli.ui.RecordingTerminal
import dev.propelmc.cli.ui.TerminalUI
import java.io.File
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class ProjectBuildTest {

  @TempDir lateinit var temp: File
  private val project by lazy { temp.canonicalFile }
  private val gradle by lazy { FakeGradleBridge(project, TerminalUI(RecordingTerminal())) }
  private val build by lazy { ProjectBuild(project, gradle) }

  private fun write(path: String) =
      File(project, path).apply {
        parentFile.mkdirs()
        writeText(path)
      }

  private fun callsOf(work: () -> Unit): List<String> {
    gradle.calls.clear()
    work()
    return gradle.calls.toList()
  }

  // ── What a change makes it forget ───────────────────────────────────

  @Test
  fun `the metadata is asked for once, and a compile does without it from then on`() {
    assertEquals(listOf("metadataFast"), callsOf { build.compiled() })
    assertEquals(listOf("compileOnly"), callsOf { build.compiled() })
    assertEquals(emptyList<String>(), callsOf { build.metadata() })
  }

  @Test
  fun `a source changes nothing about the build`() {
    build.metadata()
    val sources = listOf("src/main/java/A.java", "src/main/kotlin/B.kt").map { pathOf(it) }
    assertEquals(
        emptyList<String>(),
        callsOf {
          build.changed(sources)
          build.metadata()
        },
    )
  }

  @Test
  fun `a resource may, and a build script does`() {
    build.metadata()
    for ((path, calls) in
        mapOf(
            "src/main/resources/plugin.yml" to listOf("metadataFast"),
            "build.gradle.kts" to listOf("close", "metadataFast"),
        )) {
      assertEquals(
          calls,
          callsOf {
            build.changed(listOf(pathOf(path)))
            build.metadata()
          },
      )
    }
  }

  @Test
  fun `a refresh asks again`() {
    build.metadata()
    assertEquals(
        listOf("metadataFast"),
        callsOf {
          build.refresh()
          build.compiled()
        },
    )
  }

  @Test
  fun `what fails is not remembered`() {
    gradle.nextMetadataFastResult = MetadataResult.TaskFailed
    assertSame(MetadataResult.TaskFailed, build.compiled())
    gradle.nextMetadataFastResult = null
    build.compiled()
    gradle.nextBuildResult = false
    assertSame(MetadataResult.TaskFailed, build.compiled())
    assertEquals(listOf("metadata"), callsOf { build.packaged() })
  }

  private fun pathOf(path: String) = ProjectBuild.pathOf(File(project, path))

  // ── What goes to the server ─────────────────────────────────────────

  @Test
  fun `the build goes as the compiler left it, each library by its own name`() {
    write("classes/java/com/example/Shop.class")
    write("classes/kotlin/com/example/Extra.class")
    write("resources/plugin.yml")
    write("a/lib.jar")
    write("b/lib.jar")
    write("c/classes/Sibling.class")
    val files =
        BuildFiles(
            ProjectMetadata(
                jarPath = "build/libs/shop.jar",
                paperApiVersion = "26.3",
                mainClass = "com.example.Shop",
                pluginName = "Shop",
                projectDir = project.path,
                version = "1.0",
                classesDirs = listOf("classes/java", "classes/kotlin").map { absolute(it) },
                resourcesDir = absolute("resources"),
                runtimeClasspath =
                    listOf("a/lib.jar", "b/lib.jar", "missing.jar", "c/classes").map(::absolute),
            )
        )

    assertEquals(
        mapOf(
            "classes/0/com/example/Shop.class" to "classes/java/com/example/Shop.class",
            "classes/1/com/example/Extra.class" to "classes/kotlin/com/example/Extra.class",
            "resources/plugin.yml" to "resources/plugin.yml",
            "libs/0-lib.jar" to "a/lib.jar",
            "libs/1-lib.jar" to "b/lib.jar",
            "libs/2-classes/Sibling.class" to "c/classes/Sibling.class",
        ),
        files.files.mapValues { it.value.toFile().readText() },
    )

    val request = files.loadRequest()
    val root = "/srv/server/.propel-dev/build"
    assertEquals("Shop" to "$root/plugin.jar", request.pluginName to request.jarPath)
    assertEquals(listOf("$root/classes/0", "$root/classes/1"), request.classesDirs)
    assertEquals("$root/resources", request.resourcesDir)
    assertEquals(
        listOf("$root/libs/0-lib.jar", "$root/libs/1-lib.jar", "$root/libs/2-classes"),
        request.runtimeClasspath,
    )
  }

  @Test
  fun `a project without resources or libraries sends its classes alone`() {
    write("classes/Shop.class")
    val metadata =
        ProjectMetadata(
            jarPath = "build/libs/shop.jar",
            paperApiVersion = "26.3",
            mainClass = "Shop",
            pluginName = "Shop",
            projectDir = project.path,
            version = "1.0",
            classesDirs = listOf(absolute("classes")),
        )
    assertEquals(setOf("classes/0/Shop.class"), BuildFiles(metadata).files.keys)
  }

  private fun absolute(path: String) = File(project, path).path
}
