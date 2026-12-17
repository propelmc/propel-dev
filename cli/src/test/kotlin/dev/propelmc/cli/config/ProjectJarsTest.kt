package dev.propelmc.cli.config

import dev.propelmc.cli.testing.shopMetadata
import dev.propelmc.cli.testing.writeJar
import java.io.File
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class ProjectJarsTest {

  @TempDir lateinit var dir: File

  private val jars by lazy { ProjectJars(dir) }

  private fun jar(path: String, vararg entries: Pair<String, String>) =
      writeJar(File(dir, path), *entries)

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
  fun `knows the own plugin by the name that Bukkit gives it`() {
    jar("own.jar", "plugin.yml" to "\"name\": My Shop\n")
    jar("other.jar", "plugin.yml" to "name: My\n")

    val metadata = shopMetadata().copy(pluginName = "My Shop")

    assertTrue(jars.isOwnPlugin("own.jar", metadata))
    assertFalse(jars.isOwnPlugin("other.jar", metadata))
    assertFalse(jars.isOwnPlugin("missing.jar", metadata))
  }

  @Test
  fun `tells who downloads, by the descriptor or by what is in the jar`() {
    jar("libs/a.jar", "plugin.yml" to "name: A\nlibraries: ['a:b:1']")
    jar("libs/b.jar", "plugin.yml" to "name: B", "b/B.class" to "https://repo1.maven.org/maven2/")
    jar("libs/c.jar", "plugin.yml" to "name: C", "c/C.class" to "")

    val plugins = jars.pluginsOf(PluginSource.Path("libs"))!!

    assertEquals(listOf(true, true, false), plugins.map(jars::downloads))
    jar("libs/c.jar", "plugin.yml" to "name: C", "c/C.class" to "https://jitpack.io")
    assertTrue(jars.downloads(plugins.last()), "another version of the file")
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

  @Test
  fun `tells the plugins that an entry brings`() {
    jar("libs/a.jar", "plugin.yml" to "name: A")
    jar("libs/b.jar", "plugin.yml" to "name: B")

    val found = jars.pluginsOf(PluginSource.Path("libs"))!!

    assertEquals(listOf("A", "B"), found.map { it.descriptor.name })
    assertEquals(listOf("a.jar", "b.jar"), found.map { it.fileName })
    assertEquals(PluginSource.Path("libs/a.jar"), found.first().source, "this jar alone")
    assertEquals("B", jars.pluginsOf(PluginSource.Path("libs/b.jar"))!!.single().descriptor.name)
    jar("libs/library.jar", "a/A.class" to "")
    assertNull(jars.pluginsOf(PluginSource.Path("libs")), "one of them cannot be told")
    assertNull(jars.pluginsOf(PluginSource.Path("missing.jar")))
  }

  @Test
  fun `one from elsewhere is known once its jar is here`() {
    jar("cache/49cecb.jar", "plugin.yml" to "name: LuckPerms")
    val source = PluginSource.Modrinth("luckperms", "5.5.71")
    val here = RemoteJar("LuckPerms-5.5.71.jar", File(dir, "cache/49cecb.jar").toPath())

    val found = ProjectJars(dir, mapOf(source to here)).pluginsOf(source)!!.single()

    assertEquals("LuckPerms-5.5.71.jar", found.fileName)
    assertEquals(source, found.source)
    assertEquals("LuckPerms", found.descriptor.name)
    assertNull(jars.pluginsOf(source), "nobody has it")
    File(dir, "garbage.jar").writeText("not a zip")
    val garbage = RemoteJar("a.jar", File(dir, "garbage.jar").toPath())
    assertNull(ProjectJars(dir, mapOf(source to garbage)).pluginsOf(source))
  }
}
