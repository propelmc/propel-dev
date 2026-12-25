package dev.propelmc.cli.gradle

import dev.propelmc.cli.ui.RecordingTerminal
import dev.propelmc.cli.ui.TerminalUI
import java.io.File
import java.nio.file.Files
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/**
 * Which projects of a real build [GradleBridge] finds to have a part in it. The plugin is in the
 * root of the build or in `plugin`. It compiles against `api` and copies the jar of `boats`. Nobody
 * needs `unused`.
 */
@Tag("slow")
class GradleBridgeSiblingsIntegrationTest {

  @TempDir lateinit var temp: File
  private val root by lazy { File(temp.canonicalFile, "build-of-many") }

  @BeforeEach
  fun writeOthers() {
    write(
        "settings.gradle.kts",
        """
        rootProject.name = "many"
        include("api", "boats", "plugin", "unused")
        """,
    )
    File(root, "plugin").mkdirs()
    for (library in listOf("api", "boats", "unused")) {
      write("$library/build.gradle.kts", "plugins { java }")
      write("$library/src/main/java/$library/Some.java", "package $library; public class Some {}")
    }
  }

  /** Makes the project in [dir] the one of the plugin. */
  private fun writePlugin(dir: String = ".") {
    write("$dir/build.gradle.kts", PLUGIN)
    write("$dir/src/main/java/shop/Shop.java", "class Shop extends api.Some {}")
  }

  private fun write(path: String, text: String) =
      File(root, path).apply {
        parentFile.mkdirs()
        writeText(text.trimIndent() + "\n")
      }

  private fun bridge(project: File) = GradleBridge(project, TerminalUI(RecordingTerminal()))

  private fun GradleBridge.dirs() = siblings.map { it.dir }

  /** Those of which nothing but the scripts matters. */
  private fun GradleBridge.scriptsOnly() = siblings.filter { it.onlyScripts }.map { it.dir }

  @Test
  fun `those whose tasks ran, whether the plugin has them on its classpath or only copies them`() {
    writePlugin()
    bridge(root).use { bridge ->
      val before = System.currentTimeMillis()
      bridge.metadataFast()
      val siblings = bridge.siblings
      assertEquals(listOf("api", "boats").map { File(root, it) }, bridge.dirs())
      assertTrue(File(root, "build/plugins/boats.jar").isFile)
      val built = File(root, "build/plugins/boats.jar").lastModified()
      assertTrue(siblings.all { it.builtSince in before..built }, "$siblings, $before, $built")

      bridge.metadataFast() // Everything is up to date.
      bridge.close()
      bridge.metadataFast()
      assertEquals(siblings, bridge.siblings, "each is found once")

      write("settings.gradle.kts", """include("api", "boats", "plugin", "unused", "late")""")
      write("late/build.gradle.kts", "plugins { java }")
      write(
          "api/build.gradle.kts",
          "plugins { java }\ndependencies { implementation(project(\":late\")) }",
      )
      bridge.close()
      bridge.metadataFast()
      assertEquals(listOf("api", "boats", "late").map { File(root, it) }, bridge.dirs())
      assertTrue(bridge.siblings.last().builtSince > siblings.first().builtSince)
    }
  }

  @Test
  fun `a build that fails in one of them tells of them all the same`() {
    writePlugin()
    val broken = write("api/src/main/java/api/Broken.java", "package api; class Broken {")
    bridge(root).use { bridge ->
      assertTrue(bridge.metadataFast() is MetadataResult.TaskFailed)
      assertTrue(broken.toPath().startsWith(bridge.dirs().first().toPath()), "${bridge.siblings}")
    }
  }

  @Test
  fun `a project below the root has it as a sibling, and all are told by the way it was given`() {
    writePlugin("plugin")
    val link = File(temp.canonicalFile, "link")
    Files.createSymbolicLink(link.toPath(), root.toPath())
    bridge(File(link, "plugin")).use { bridge ->
      bridge.metadataFast()
      assertEquals(listOf(link, File(link, "api"), File(link, "boats")), bridge.dirs())
      assertEquals(listOf(link), bridge.scriptsOnly(), "nothing of the root's own was built")
    }
  }

  @Test
  fun `a directory of projects may have a script for them`() {
    writePlugin()
    write("settings.gradle.kts", """include("api", "boats", "libs:late")""")
    write("libs/late/build.gradle.kts", "plugins { java }")
    write("libs/build.gradle.kts", "")
    write(
        "api/build.gradle.kts",
        "plugins { java }\ndependencies { implementation(project(\":libs:late\")) }",
    )
    bridge(root).use { bridge ->
      bridge.metadataFast()
      val found = listOf("api", "boats", "libs", "libs/late").map { File(root, it) }
      assertEquals(found, bridge.dirs())
      assertEquals(listOf(File(root, "libs")), bridge.scriptsOnly())
    }
  }

  @Test
  fun `where a script is wrong, those of all projects matter until one build gets to its tasks`() {
    writePlugin("plugin")
    write("api/build.gradle.kts", "plugins { java")
    bridge(File(root, "plugin")).use { bridge ->
      assertTrue(bridge.metadataFast() is MetadataResult.TaskFailed)
      val others = listOf(".", "api", "boats", "unused").map { File(root, it).normalize() }
      assertEquals(others, bridge.dirs())
      assertEquals(others, bridge.scriptsOnly())

      write("api/build.gradle.kts", "plugins { java }")
      bridge.close()
      bridge.metadataFast()
      assertEquals(listOf(root, File(root, "api"), File(root, "boats")), bridge.dirs())
      assertEquals(listOf(root), bridge.scriptsOnly())
    }
  }

  @Test
  fun `where the settings are wrong, they are found`() {
    writePlugin("plugin")
    write("settings.gradle.kts", "include(")
    bridge(File(root, "plugin")).use { bridge ->
      assertTrue(bridge.metadataFast() is MetadataResult.TaskFailed)
      assertEquals(listOf(root), bridge.scriptsOnly())
    }
  }

  @Test
  fun `a link to the project alone leads to none of the others`() {
    writePlugin("plugin")
    val link = File(temp.canonicalFile, "link")
    Files.createSymbolicLink(link.toPath(), File(root, "plugin").toPath())
    bridge(link).use { bridge ->
      bridge.metadataFast()
      assertEquals(listOf(root, File(root, "api"), File(root, "boats")), bridge.dirs())
    }
  }

  /** Writes the script of one that says that a build uses these [jars]. */
  private fun writeWithJars(vararg jars: String) {
    val paths = jars.joinToString { "\"\\\"\" + file(\"$it\").path + \"\\\"\"" }
    write(
        "build.gradle.kts",
        """
        tasks.register("propelMetadataFast") {
          doLast {
            val jars = listOf($paths).joinToString()
            file("build/propel").mkdirs()
            file("build/propel/metadata.json").writeText("{ jarPath: 'a.jar', localJars: [${'$'}jars] }")
          }
        }
        """,
    )
  }

  @Test
  fun `where the project keeps jars is known from the first build that uses them`() {
    write("settings.gradle.kts", "")
    writeWithJars("libs/api.jar", "libs/gui.jar")
    val link = File(temp.canonicalFile, "link")
    Files.createSymbolicLink(link.toPath(), root.toPath())
    bridge(link).use { bridge ->
      val before = System.currentTimeMillis()
      bridge.metadataFast()
      val libs = bridge.localLibraries.single()
      assertEquals(File(link, "libs"), libs.dir, "as the session has the project")
      val built = File(root, "build/propel/metadata.json").lastModified()
      assertTrue(libs.builtSince in before..built, "$libs, $before, $built")

      writeWithJars("other/economy.jar", "libs/api.jar")
      bridge.close()
      bridge.metadataFast()
      assertEquals(libs, bridge.localLibraries.first())
      assertEquals(listOf("libs", "other"), bridge.localLibraries.map { it.dir.name })
    }
  }

  @Test
  fun `a build of one project has none`() {
    write("settings.gradle.kts", "rootProject.name = \"one\"")
    write("build.gradle.kts", """tasks.register("propelMetadataFast")""")
    bridge(root).use { bridge ->
      bridge.metadataFast()
      assertEquals(emptyList<File>(), bridge.dirs())
    }
  }

  private companion object {
    const val PLUGIN =
        """
        plugins { java }
        dependencies { implementation(project(":api")) }
        val copyBoats = tasks.register<Copy>("copyBoats") {
          from(project(":boats").tasks.named("jar"))
          into(layout.buildDirectory.dir("plugins"))
        }
        tasks.register("propelMetadataFast") { dependsOn("classes", copyBoats) }
        """
  }
}
