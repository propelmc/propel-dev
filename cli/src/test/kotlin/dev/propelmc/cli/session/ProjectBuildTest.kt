package dev.propelmc.cli.session

import dev.propelmc.cli.gradle.MetadataResult
import dev.propelmc.cli.testing.FakeGradleBridge
import dev.propelmc.cli.testing.shopMetadata
import dev.propelmc.cli.ui.RecordingTerminal
import dev.propelmc.cli.ui.TerminalUI
import dev.propelmc.cli.watch.FileWatcher
import java.io.File
import org.junit.jupiter.api.Assertions.assertEquals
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

  @Test
  fun `every compile asks the build where everything is`() {
    val before = gradle.nextMetadataFast!!
    assertEquals(MetadataResult.Success(before), build.compile())
    val moved = before.copy(classesDirs = listOf("elsewhere"))
    gradle.nextMetadataFast = moved
    assertEquals(MetadataResult.Success(moved), build.compile())
    assertEquals(listOf("metadata"), callsOf { build.pack() })
  }

  @Test
  fun `a build script is read again once it has changed, or when somebody asks for that`() {
    val others = listOf("src/main/java/A.java", "src/main/resources/plugin.yml").map(::pathOf)
    assertEquals(emptyList<String>(), callsOf { build.changed(others) })
    assertEquals(
        listOf("close"),
        callsOf { build.changed(others + pathOf("gradle/libs.versions.toml")) },
    )
    assertEquals(listOf("close"), callsOf { build.forget() })
  }

  @Test
  fun `so is that of a sibling, as soon as the project is known to be one`() {
    val script = listOf(pathOf("api/build.gradle"))
    assertEquals(emptyList<String>(), callsOf { build.changed(script) })
    gradle.joinedBy(file("api"))
    assertEquals(listOf("close"), callsOf { build.changed(script) })
    assertEquals(emptyList<String>(), callsOf { build.changed(listOf(pathOf("api/src/A.java"))) })
  }

  private fun pathOf(path: String) = FileWatcher.pathOf(File(project, path))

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
            shopMetadata(
                project,
                listOf("classes/java", "classes/kotlin").map(::file),
                file("resources"),
                listOf("a/lib.jar", "b/lib.jar", "missing.jar", "c/classes").map(::file),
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
        files.files().mapValues { it.value.toFile().readText() },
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
    val metadata = shopMetadata(project, listOf(file("classes")))
    assertEquals(setOf("classes/0/Shop.class"), BuildFiles(metadata).files().keys)
  }

  private fun file(path: String) = File(project, path)
}
