package dev.propelmc.cli.gradle

import dev.propelmc.cli.config.PluginDescriptor
import dev.propelmc.cli.testing.leaveBuild
import dev.propelmc.cli.testing.shopMetadata
import dev.propelmc.cli.ui.RecordingTerminal
import dev.propelmc.cli.ui.TerminalUI
import java.io.File
import java.io.IOException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/** What is read of a build: the file of the init script, and the descriptor in the resources. */
class ProjectMetadataTest {

  @TempDir lateinit var project: File
  private val resources by lazy { File(project, "resources").apply { mkdirs() } }

  private fun read(vararg descriptors: Pair<String, String>, build: String = ""): ProjectMetadata? {
    for ((name, content) in descriptors) File(resources, name).writeText(content)
    val written = File(project, "metadata.json")
    written.writeText("""{"jarPath":"a.jar","resourcesDir":"${resources.path}"$build}""")
    return ProjectMetadata.read(written)
  }

  @Test
  fun `the plugin is what its descriptor says`() {
    val yml =
        """
        name: My Shop
        main: com.acme.shop.Shop
        prefix: Market Hall
        version: 1
        load: startup
        depend: [Vault]
        softdepend: [My Lib]
        loadbefore: [Signs]
        provides: [Market]
        """
            .trimIndent()
    val metadata = read("plugin.yml" to yml)!!
    assertEquals("com.acme.shop.Shop", metadata.mainClass)
    assertTrue(metadata.startsEarly)
    assertEquals("Market Hall", metadata.logPrefix)
    assertEquals(
        PluginDescriptor(
            "My_Shop",
            provides = listOf("Market"),
            depend = listOf("Vault"),
            softdepend = listOf("My_Lib"),
            loadbefore = listOf("Signs"),
        ),
        metadata.descriptor,
    )
  }

  @Test
  fun `where there are both, a Paper plugin is one`() {
    val both = arrayOf("plugin.yml" to "name: Shop\n", "paper-plugin.yml" to "name: Shop\n")
    assertTrue(read(*both)!!.paperPlugin)
  }

  @Test
  fun `without a descriptor there is no plugin, and one that is wrong is named`() {
    assertNull(read())
    for ((yml, problem) in
        mapOf(
            "name: [" to "plugin.yml is not valid YAML",
            "- a" to "plugin.yml is no table",
            "main: a.A" to "plugin.yml has no name that Paper takes",
            "name: 'Shöp'" to "plugin.yml has no name that Paper takes",
        )) {
      val error = assertThrows(IOException::class.java) { read("plugin.yml" to yml) }
      assertTrue(error.message!!.startsWith(problem), error.message)
    }
  }

  @Test
  fun `the server's version is that of the API`() {
    fun versionOf(api: String) =
        read("plugin.yml" to "name: Shop", build = ""","serverApi":"$api"""")!!.paperVersion
    assertEquals("1.21.11", versionOf("1.21.11-R0.1-SNAPSHOT"))
    assertEquals("26.3", versionOf("26.3.build.277-stable"))
    assertEquals("", versionOf(""))
  }

  @Test
  fun `knows what the last build said, if it can be read`() {
    val bridge = GradleBridge(project, TerminalUI(RecordingTerminal()))
    assertNull(bridge.lastMetadata(), "there was none")
    val shop = shopMetadata(resourcesDir = resources)
    leaveBuild(project, shop)
    assertEquals(shop, bridge.lastMetadata())
    for (broken in listOf("", "{\"jarPath\": \"bui", "{}", "[]")) {
      File(project, "build/propel/metadata.json").writeText(broken)
      assertNull(bridge.lastMetadata(), broken)
    }
    leaveBuild(project, shop)
    resources.deleteRecursively()
    assertNull(bridge.lastMetadata(), "its results are gone")
  }

  @Test
  fun `the agent records the main class's parent package, but never a top-level one`() {
    fun recorded(mainClass: String) =
        ProjectMetadata("a.jar", "1.21", mainClass, "A", "1").recordedPackages

    assertEquals(listOf("com.acme"), recorded("com.acme.plugin.Main"))
    assertEquals(listOf("com.acme"), recorded("com.acme.Main"))
    assertEquals(listOf("acme"), recorded("acme.Main"))
    assertEquals(emptyList<String>(), recorded("Main"))
  }
}
