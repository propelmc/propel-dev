package dev.propelmc.companion.host

import dev.propelmc.companion.testing.pluginJar
import java.io.File
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/** The cases are those of the CLI's `PluginDescriptorTest`, which has to read the same. */
class PaperDependenciesTest {

  @TempDir lateinit var dir: File

  private fun read(paperYml: String?) =
      PaperDependencies.of(pluginJar(File(dir, "a.jar"), "A", paperYml = paperYml)).let {
        it.required to it.optional
      }

  private val none = emptyList<String>() to emptyList<String>()

  @Test
  fun `reads what the plugin and its bootstrapper need and use`() {
    val yml =
        """
        name: A
        dependencies:
          server:
            LuckPerms:
              required: false
            ProtocolLib:
              join-classpath: false
            Dotted.Name:
              load: AFTER
          bootstrap:
            Boot:
              required: false
            Core:
              required: true
        """
            .trimIndent()
    assertEquals(
        listOf("ProtocolLib", "Dotted.Name", "Core") to listOf("LuckPerms", "Boot"),
        read(yml),
    )
  }

  @Test
  fun `and in the form that Paper had at first`() {
    val yml = "name: A\ndependencies:\n  - name: Vault\n    required: false\n  - name: Core\n"
    assertEquals(listOf("Core") to listOf("Vault"), read(yml))
  }

  @Test
  fun `whoever asks for nobody, or cannot be read, needs nobody`() {
    assertEquals(none, read("name: A"))
    assertEquals(none, read(null), "a plugin of Bukkit's")
    assertEquals(none, read("name: 'A"))
    val garbage = File(dir, "garbage.jar").apply { writeText("not a zip") }
    assertEquals(PaperDependencies.NONE, PaperDependencies.of(garbage))
  }
}
