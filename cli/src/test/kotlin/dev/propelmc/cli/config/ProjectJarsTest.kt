package dev.propelmc.cli.config

import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class ProjectJarsTest {

  @TempDir lateinit var dir: File

  private val jars by lazy { ProjectJars(dir) }

  private fun jar(path: String, vararg entries: Pair<String, String>) {
    val file = File(dir, path).apply { parentFile.mkdirs() }
    ZipOutputStream(file.outputStream()).use { zip ->
      for ((name, text) in entries) {
        zip.putNextEntry(ZipEntry(name))
        zip.write(text.toByteArray())
      }
    }
  }

  @Test
  fun `lists a directory's jars as Propel takes them`() {
    for (name in listOf("b.jar", "a.JAR", ".hidden.jar", "notes.txt")) {
      File(dir, "libs/$name").apply { parentFile.mkdirs() }.writeText("x")
    }
    File(dir, "libs/dir.jar").mkdirs()

    assertEquals(listOf("libs/a.JAR", "libs/b.jar"), jars.inDirectory("./libs/"))
    File(dir, "root.jar").writeText("x")
    assertEquals(listOf("./root.jar"), jars.inDirectory("."))
  }

  @Test
  fun `a file or nothing at all is no directory`() {
    File(dir, "a.jar").writeText("x")
    assertNull(jars.inDirectory("a.jar"))
    assertNull(jars.inDirectory("missing"))
  }

  @Test
  fun `reads the plugin's name however it is quoted`() {
    jar("plain.jar", "plugin.yml" to "main: a.A\nname: MyPlugin # mine\n")
    jar("quoted.jar", "plugin.yml" to "name: 'My-Plugin'\n")
    jar("double.jar", "plugin.yml" to "name: \"My_Plugin\"\r\n")
    jar("nested.jar", "plugin.yml" to "commands:\n  name: nope\n")

    assertEquals("MyPlugin", jars.pluginName("plain.jar"))
    assertEquals("My-Plugin", jars.pluginName("quoted.jar"))
    assertEquals("My_Plugin", jars.pluginName("double.jar"))
    assertNull(jars.pluginName("nested.jar"))
  }

  @Test
  fun `Paper's descriptor goes before Bukkit's, as on the server`() {
    jar("both.jar", "plugin.yml" to "name: Old\n", "paper-plugin.yml" to "name: New\n")
    assertEquals("New", jars.pluginName("both.jar"))
  }

  @Test
  fun `what is no plugin jar has no name`() {
    jar("library.jar", "a/A.class" to "")
    File(dir, "garbage.jar").writeText("not a zip")

    assertNull(jars.pluginName("library.jar"))
    assertNull(jars.pluginName("garbage.jar"))
    assertNull(jars.pluginName("missing.jar"))
  }
}
