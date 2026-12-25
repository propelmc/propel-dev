package dev.propelmc.cli.gradle

import java.io.File
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class PaperVersionDetectorTest {

  @TempDir lateinit var dir: File

  private fun detect(line: String, path: String = "build.gradle.kts"): String? {
    val file = File(dir, path).apply { parentFile.mkdirs() }
    file.writeText("version = \"9.9.9\"\n$line\n")
    return PaperVersionDetector.detect(dir).also { file.delete() }
  }

  @Test
  fun `the spellings of a Paper dependency`() {
    assertEquals(
        "1.21.4",
        detect("compileOnly(\"io.papermc.paper:paper-api:1.21.4-R0.1-SNAPSHOT\")"),
    )
    assertEquals("26.3", detect("compileOnly(\"io.papermc.paper:paper-api:26.3.build.+\")"))
    assertEquals(
        "26.3",
        detect("compileOnly(\"io.papermc.paper:paper-api:26.3.build.277-stable\")"),
    )
    assertEquals("26.1.2", detect("paperweight.paperDevBundle(\"26.1.2.build.40-stable\")"))
    assertEquals("26.3", detect("paper-api = { strictly = \"[26.3.build,)\" }"))
    assertEquals(
        "1.21.4-pre1",
        detect("compileOnly(\"io.papermc.paper:paper-api:1.21.4-pre1-R0.1-SNAPSHOT\")"),
    )
  }

  @Test
  fun `a Groovy build, a version catalog and properties are read too`() {
    val line = "paper = \"1.21.4-R0.1-SNAPSHOT\""
    for (path in listOf("build.gradle", "gradle/libs.versions.toml", "gradle.properties")) {
      assertEquals("1.21.4", detect(line, path), path)
    }
  }

  @Test
  fun `the files of the build's root count too, after the project's own`() {
    val project = File(dir, "plugins/shop").apply { mkdirs() }
    File(dir, "gradle").mkdirs()
    File(dir, "gradle/libs.versions.toml").writeText("paper = \"1.21.4-R0.1-SNAPSHOT\"")
    assertNull(PaperVersionDetector.detect(project), "nobody says that these are one build")
    File(dir, "settings.gradle.kts").writeText("")
    assertEquals("1.21.4", PaperVersionDetector.detect(project))
    File(project, "gradle.properties").writeText("paper=1.20.6-R0.1-SNAPSHOT")
    assertEquals("1.20.6", PaperVersionDetector.detect(project))
  }

  @Test
  fun `a version that is not Paper's is not taken for it`() {
    assertNull(detect("compileOnly(\"org.spigotmc:spigot-api:1.21.4-R0.1-SNAPSHOT\")"))
    assertNull(detect("id(\"io.papermc.paperweight.userdev\") version \"2.0.0\""))
    assertNull(PaperVersionDetector.detect(dir), "nor is no build at all")
  }
}
