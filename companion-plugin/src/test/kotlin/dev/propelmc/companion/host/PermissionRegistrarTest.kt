@file:Suppress("DEPRECATION") // Bukkit deprecates plugin.yml's own types; they are under test

package dev.propelmc.companion.host

import java.util.logging.Logger
import org.bukkit.permissions.Permission
import org.bukkit.permissions.PermissionDefault
import org.bukkit.plugin.PluginDescriptionFile
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockbukkit.mockbukkit.MockBukkit
import org.mockbukkit.mockbukkit.ServerMock

class PermissionRegistrarTest {

  private lateinit var server: ServerMock
  private lateinit var registrar: PermissionRegistrar

  @BeforeEach
  fun setUp() {
    server = MockBukkit.mock()
    registrar = PermissionRegistrar(server, Logger.getLogger("PermissionRegistrarTest"))
  }

  @AfterEach
  fun tearDown() {
    MockBukkit.unmock()
  }

  // ── happy path ──────────────────────────────────────────────────────

  @Test
  fun `register adds permissions`() {
    val description = description("my.fly" to "Allows flight", "my.tp" to "Allows teleport")
    registrar.register(description)

    assertNotNull(server.pluginManager.getPermission("my.tp"))
    assertNotNull(server.pluginManager.getPermission("my.fly"))
    assertEquals("Allows flight", server.pluginManager.getPermission("my.fly")!!.description)
  }

  @Test
  fun `a permission another plugin registered is kept and the rest still register`() {
    val theirs = Permission("my.fly", "theirs")
    server.pluginManager.addPermission(theirs)

    registrar.register(description("my.fly" to "ours", "my.tp" to "tp"))

    assertSame(theirs, server.pluginManager.getPermission("my.fly"))
    assertNotNull(server.pluginManager.getPermission("my.tp"))
  }

  // ── permission default ──────────────────────────────────────────────

  @Test
  fun `register preserves permission default`() {
    val yaml = buildString {
      appendLine("name: MyPlugin")
      appendLine("main: com.example.MyPlugin")
      appendLine("version: 1.0")
      appendLine("permissions:")
      appendLine("  my.public:")
      appendLine("    description: Available to everyone")
      appendLine("    default: true")
      appendLine("  my.opOnly:")
      appendLine("    description: Op-only")
      appendLine("    default: op")
    }
    registrar.register(PluginDescriptionFile(yaml.byteInputStream()))

    val pub = server.pluginManager.getPermission("my.public")!!
    val opOnly = server.pluginManager.getPermission("my.opOnly")!!
    assertEquals(PermissionDefault.TRUE, pub.default)
    assertEquals(PermissionDefault.OP, opOnly.default)
  }

  // ── children cascade ────────────────────────────────────────────────

  @Test
  fun `register adds a parent permission with children mapping`() {
    val yaml = buildString {
      appendLine("name: MyPlugin")
      appendLine("main: com.example.MyPlugin")
      appendLine("version: 1.0")
      appendLine("permissions:")
      appendLine("  my.admin:")
      appendLine("    description: Admin")
      appendLine("    children:")
      appendLine("      my.fly: true")
      appendLine("      my.tp: true")
    }
    registrar.register(PluginDescriptionFile(yaml.byteInputStream()))

    val admin = server.pluginManager.getPermission("my.admin")!!
    assertEquals(true, admin.children["my.fly"])
    assertEquals(true, admin.children["my.tp"])
  }

  // ── helpers ─────────────────────────────────────────────────────────

  private fun description(vararg perms: Pair<String, String>): PluginDescriptionFile {
    val yaml = buildString {
      appendLine("name: MyPlugin")
      appendLine("main: com.example.MyPlugin")
      appendLine("version: 1.0")
      if (perms.isNotEmpty()) {
        appendLine("permissions:")
        for ((name, desc) in perms) {
          appendLine("  $name:")
          appendLine("    description: $desc")
        }
      }
    }
    return PluginDescriptionFile(yaml.byteInputStream())
  }
}
