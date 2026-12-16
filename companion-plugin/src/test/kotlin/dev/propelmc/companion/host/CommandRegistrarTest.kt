@file:Suppress("DEPRECATION") // Bukkit deprecates plugin.yml's own types; they are under test

package dev.propelmc.companion.host

import dev.propelmc.companion.testing.AliasesServerMock
import dev.propelmc.companion.testing.recordingLogger
import org.bukkit.command.PluginCommand
import org.bukkit.command.SimpleCommandMap
import org.bukkit.help.GenericCommandHelpTopic
import org.bukkit.plugin.PluginDescriptionFile
import org.bukkit.plugin.java.JavaPlugin
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockbukkit.mockbukkit.MockBukkit
import org.mockbukkit.mockbukkit.ServerMock

class CommandRegistrarTest {

  private lateinit var server: ServerMock
  private lateinit var plugin: JavaPlugin
  private lateinit var registrar: CommandRegistrar
  private val warnings = mutableListOf<String>()

  @BeforeEach
  fun setUp() {
    server = MockBukkit.mock(AliasesServerMock())
    plugin = MockBukkit.createMockPlugin("MyPlugin")
    registrar = CommandRegistrar(server, recordingLogger(warnings))
  }

  @AfterEach
  fun tearDown() {
    MockBukkit.unmock()
  }

  @Test
  fun `every command is registered for the plugin under its lowercase name`() {
    registrar.register(plugin, description("Fly" to emptyMap(), "tp" to emptyMap()))

    for (name in listOf("fly", "tp", "myplugin:fly")) {
      val command = assertInstanceOf(PluginCommand::class.java, server.commandMap.getCommand(name))
      assertSame(plugin, command.plugin)
    }
    assertEquals(emptyList<String>(), warnings)
  }

  @Test
  fun `a plugin without commands registers nothing`() {
    val before = server.commandMap.knownCommands.size
    registrar.register(plugin, description())
    assertEquals(before, server.commandMap.knownCommands.size)
  }

  @Test
  fun `description usage permission and aliases are carried over`() {
    registrar.register(
        plugin,
        description(
            "fly" to
                mapOf(
                    "description" to "Toggle flight",
                    "usage" to "/fly",
                    "permission" to "myplugin.fly",
                    "aliases" to listOf("flight", "f"),
                ),
            "tp" to mapOf("aliases" to "teleport"),
        ),
    )

    val fly = server.commandMap.getCommand("fly")!!
    assertEquals("Toggle flight", fly.description)
    assertEquals("/fly", fly.usage)
    assertEquals("myplugin.fly", fly.permission)
    assertEquals(listOf("flight", "f"), fly.aliases)
    assertSame(fly, server.commandMap.getCommand("f"))
    assertEquals(listOf("teleport"), server.commandMap.getCommand("tp")!!.aliases)
  }

  @Test
  fun `a name another plugin holds is reported and stays reachable under its prefix`() {
    val other = MockBukkit.createMockPlugin("Other")
    val otherDescription =
        PluginDescriptionFile(
            "name: Other\nmain: x.O\nversion: 1\ncommands:\n  fly:\n".byteInputStream()
        )
    registrar.register(other, otherDescription)

    registrar.register(plugin, description("fly" to emptyMap()))

    assertTrue(warnings.single().contains("/myplugin:fly"), warnings.toString())
    assertNotNull(server.commandMap.getCommand("myplugin:fly"))
    assertSame(other, (server.commandMap.getCommand("fly") as PluginCommand).plugin)
  }

  @Test
  fun `every command gets a help topic`() {
    registrar.register(plugin, description("fly" to mapOf("description" to "Toggle flight")))

    val topic = server.helpMap.getHelpTopic("/fly")
    assertInstanceOf(GenericCommandHelpTopic::class.java, topic)
    assertEquals("Toggle flight", topic!!.shortText)
  }

  @Test
  fun `an alias that the server has dropped, as its command was not there, works now`() {
    MockBukkit.unmock()
    server = MockBukkit.mock(AliasesServerMock(mapOf("up" to arrayOf("fly"))))
    plugin = MockBukkit.createMockPlugin("MyPlugin")
    val commands = server.commandMap as SimpleCommandMap
    commands.registerServerAliases()
    assertNull(commands.getCommand("up"))

    CommandRegistrar(server, recordingLogger(warnings))
        .register(plugin, description("fly" to emptyMap()))

    assertNotNull(commands.getCommand("up"))
  }

  private fun description(vararg commands: Pair<String, Map<String, Any>>): PluginDescriptionFile {
    val yaml = buildString {
      appendLine("name: MyPlugin")
      appendLine("main: com.example.MyPlugin")
      appendLine("version: 1.0")
      if (commands.isNotEmpty()) {
        appendLine("commands:")
        for ((name, opts) in commands) {
          appendLine("  $name:")
          for ((key, value) in opts) {
            when (value) {
              is List<*> -> appendLine("    $key: [${value.joinToString(", ")}]")
              else -> appendLine("    $key: $value")
            }
          }
        }
      }
    }
    return PluginDescriptionFile(yaml.byteInputStream())
  }
}
