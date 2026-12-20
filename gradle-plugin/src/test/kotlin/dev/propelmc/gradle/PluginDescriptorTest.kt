package dev.propelmc.gradle

import java.io.File
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir

class PluginDescriptorTest {

  @TempDir lateinit var resources: File

  private fun write(name: String, content: String) =
      File(resources, name).writeText(content.trimIndent())

  @Test
  fun `no descriptor reads as null`() {
    assertNull(PluginDescriptor.read(resources))
  }

  @Test
  fun `plugin yml fields are read`() {
    write(
        "plugin.yml",
        """
        name: Hand
        main: com.example.Hand
        version: 1
        api-version: '1.21'
        load: start-up
        depend: [Vault]
        softdepend: PlaceholderAPI
        loadbefore: [Essentials, null]
        provides: [Market]
        """,
    )
    assertEquals(
        PluginDescriptor(
            name = "Hand",
            main = "com.example.Hand",
            apiVersion = "1.21",
            load = "STARTUP",
            depend = listOf("Vault"),
            softDepend = listOf("PlaceholderAPI"),
            loadBefore = listOf("Essentials"),
            provides = listOf("Market"),
        ),
        PluginDescriptor.read(resources),
    )
  }

  @Test
  fun `paper-plugin yml wins and its server dependencies are split by required`() {
    write("plugin.yml", "name: Ignored\nmain: x.Y")
    write(
        "paper-plugin.yml",
        """
        name: Paper
        main: com.example.Paper
        bootstrapper: com.example.Boot
        load: POSTWORLD
        dependencies:
          bootstrap:
            Early: { load: BEFORE }
          server:
            Vault: { load: BEFORE }
            Maps: { required: false }
            Plain:
        """,
    )
    assertEquals(
        PluginDescriptor(
            name = "Paper",
            main = "com.example.Paper",
            load = "POSTWORLD",
            bootstrapper = "com.example.Boot",
            paperPlugin = true,
            depend = listOf("Vault", "Plain"),
            softDepend = listOf("Maps"),
        ),
        PluginDescriptor.read(resources),
    )
  }

  @Test
  fun `a paper-plugin yml without dependencies has none`() {
    write("paper-plugin.yml", "name: P\nmain: x.P")
    val descriptor = checkNotNull(PluginDescriptor.read(resources))
    assertEquals(emptyList<String>(), descriptor.depend + descriptor.softDepend)
  }

  @Test
  fun `broken YAML names the file`() {
    write("plugin.yml", "name: [unclosed")
    val error = assertThrows<IllegalStateException> { PluginDescriptor.read(resources) }
    assertTrue(error.message!!.contains("plugin.yml is not valid YAML"), error.message)
  }

  @Test
  fun `a descriptor that is not a mapping is refused`() {
    write("plugin.yml", "- just\n- a list")
    val error = assertThrows<IllegalStateException> { PluginDescriptor.read(resources) }
    assertTrue(error.message!!.contains("must be a YAML mapping"), error.message)
  }
}
