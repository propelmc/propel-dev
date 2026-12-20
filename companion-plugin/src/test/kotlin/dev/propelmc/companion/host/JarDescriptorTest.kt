package dev.propelmc.companion.host

import dev.propelmc.cli.config.PluginDescriptor
import java.io.File
import java.io.IOException
import java.nio.file.FileSystems
import java.nio.file.Files
import java.util.jar.Attributes
import java.util.jar.JarEntry
import java.util.jar.JarFile
import java.util.jar.JarOutputStream
import java.util.jar.Manifest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class JarDescriptorTest {

  @TempDir lateinit var dir: File
  private var made = 0

  private fun jar(bukkit: String?, paper: String?, namespace: String? = null): File {
    val manifest = Manifest()
    manifest.mainAttributes[Attributes.Name.MANIFEST_VERSION] = "1.0"
    if (namespace != null) manifest.mainAttributes.putValue(NAMESPACE, namespace)
    val file = File(dir, "${made++}.jar")
    JarOutputStream(file.outputStream(), manifest).use { out ->
      for ((name, text) in listOf(PLUGIN_YML to bukkit, PAPER_PLUGIN_YML to paper)) {
        if (text == null) continue
        out.putNextEntry(JarEntry(name))
        out.write(text.toByteArray())
      }
    }
    return file
  }

  private fun read(bukkit: String?, paper: String? = null) = JarDescriptor.read(jar(bukkit, paper))

  // ── The same as the CLI ─────────────────────────────────────────────

  private val bukkits =
      listOf(
          null,
          BUKKIT,
          "$BUKKIT\nprovides: [Old, Older One]\ndepend: [My Vault, Core]\nloadbefore: [Map]",
          "$BUKKIT\nsoftdepend: [Boot]\nload: start-up",
          "$BUKKIT\nload: STARTUP",
          "$BUKKIT\nload:",
          "$BUKKIT\ndepend: Vault",
          "$BUKKIT\nprovides: Old",
          "$BUKKIT\nsoftdepend: [Vault, null, 3]",
          "$BUKKIT\ncommands: [a]",
          "$BUKKIT\ncommands:",
          "$BUKKIT\ncommands: { a: { usage: x }, b: }",
          "$BUKKIT\ncommands: { a: x }",
          "$BUKKIT\npermissions: [a]",
          "$BUKKIT\nauthors: Steve",
          "$BUKKIT\nload: sometime",
          "$BUKKIT\nlibraries: ['a:b:1']",
          "$BUKKIT\npaper-plugin-loader: a.Loader",
          BUKKIT.replace("My Lib", "My_Lib"),
          BUKKIT.replace("My Lib", "Other"),
          BUKKIT.replace("My Lib", "My/Lib"),
          BUKKIT.replace("a.B", "a.Other"),
          BUKKIT.replace("version: 1", "version:"),
          BUKKIT.replace("version: 1\n", ""),
          BUKKIT.replace("'1.21'", ""),
          BUKKIT.replace("api-version: '1.21'", ""),
          "name: [My Lib",
          "just text",
          "",
          "name: !!java.io.File [a]",
      )

  private val papers =
      listOf(
          null,
          PAPER,
          "$PAPER\nbootstrapper: a.Boot",
          "$PAPER\nbootstrapper:",
          "$PAPER\nloader: a.Loader",
          "$PAPER\nloader:",
          "$PAPER\nload: STARTUP\nprovides: [Old]",
          "$PAPER\nmain: a.Other",
          PAPER.replace("My_Lib", "Other"),
          "$PAPER\ndependencies:",
          "$PAPER\ndependencies: { server: { Shop: { load: AFTER } } }",
          "$PAPER\ndependencies: { server: { Shop: { load: after, required: false }, Core: } }",
          "$PAPER\ndependencies: { server: { 'My Vault': {}, Dotted.Name: { required: false } } }",
          "$PAPER\ndependencies: { server: { Vault: text }, bootstrap: { Boot: { load: BEFORE } } }",
          "$PAPER\ndependencies: { server: [Vault], bootstrap: }",
          "$PAPER\ndependencies: { server: { Vault: { required: 'False' }, My Vault: {}, Core: {} } }",
          "$PAPER\ndependencies: [{ name: Vault, required: true }, { name: My Core }, { x: y }]",
          "$PAPER\ndependencies: [{ name: Vault, required: false }, { name: My Core }, text]",
          "$PAPER\nload-before: [{ name: Map }]\nload-after: [{ name: Vault }]",
          "name: {",
      )

  @Test
  fun `whatever is in a jar, the CLI and the companion make the same of it`() {
    for (bukkit in bukkits) for (paper in papers) {
      val jar = jar(bukkit, paper)
      val what = "$bukkit\n--\n$paper"
      val there = PluginDescriptor.read(jar.toPath())
      val here = JarDescriptor.read(jar)
      assertEquals(there?.here(), here?.node, what)
      assertEquals(there?.isPaperPlugin, here?.isPaperPlugin, what)
      assertEquals(there?.whenRunning?.here(), here?.whenRunning, what)
    }
  }

  // ── What that is ────────────────────────────────────────────────────

  @Test
  fun `a Paper plugin says in its own way whom it needs, and comes before or after`() {
    val paper =
        """
        dependencies:
          server:
            LuckPerms: { required: false }
            ProtocolLib: { join-classpath: false }
            Dotted.Name: { load: AFTER }
            Nothing:
          bootstrap:
            Boot: { required: false }
            Core: { required: true }
        """
            .trimIndent()
    val node = read(bukkit = null, "$PAPER\n$paper")!!.node
    assertEquals(listOf("ProtocolLib", "Dotted.Name", "Core"), node.depend)
    assertEquals(listOf("LuckPerms", "Boot"), node.softdepend)
    assertEquals(listOf("Dotted.Name"), node.loadbefore)
  }

  @Test
  fun `and in the form that Paper had at first`() {
    val paper =
        "$PAPER\ndependencies:\n  - name: Vault\n  - name: Core\n    required: true\n" +
            "load-before:\n  - name: Map\nload-after:\n  - name: Chat\n"
    val node = read(bukkit = null, paper)!!.node
    assertEquals(listOf("Core"), node.depend)
    assertEquals(listOf("Vault", "Map", "Chat"), node.softdepend)
    assertEquals(listOf("Map"), node.loadbefore)
  }

  @Test
  fun `to a running server it is Bukkit's, in the order that Paper would mind`() {
    val paper = "$PAPER\ndependencies: { server: { Vault: {}, Map: { load: AFTER } } }"
    val late = read("$BUKKIT\nsoftdepend: [Core]", paper)!!.whenRunning!!
    assertEquals(emptyList<String>(), late.depend)
    assertEquals(listOf("Core", "Vault"), late.softdepend)
    assertEquals(listOf("Map"), late.loadbefore)
  }

  @Test
  fun `the copy says the names that Paper would have known`() {
    for ((said, then) in mapOf(null to "mojang", "spigot" to "spigot")) {
      val jar = jar(BUKKIT, PAPER, said)
      sign(jar)
      JarDescriptor.giveBukkitForm(jar)
      JarFile(jar).use {
        assertEquals(then, it.manifest.mainAttributes.getValue(NAMESPACE))
        assertEquals(said != null, it.getEntry("META-INF/ANY.SF") != null, "would not be right")
        it.getInputStream(it.getEntry(PLUGIN_YML)).readAllBytes()
      }
    }
  }

  @Test
  fun `also where there is no manifest`() {
    val jar = jar(BUKKIT, PAPER)
    FileSystems.newFileSystem(jar.toPath()).use { Files.delete(it.getPath("META-INF/MANIFEST.MF")) }
    JarDescriptor.giveBukkitForm(jar)
    val namespace = JarFile(jar).use { it.manifest.mainAttributes.getValue(NAMESPACE) }
    assertEquals("mojang", namespace)
  }

  private fun sign(jar: File) {
    FileSystems.newFileSystem(jar.toPath()).use {
      Files.writeString(it.getPath("META-INF/ANY.SF"), "Signature-Version: 1.0\r\n\r\n")
    }
  }

  @Test
  fun `only what can be Bukkit's is made so`() {
    val both = jar(BUKKIT, PAPER)
    JarDescriptor.giveBukkitForm(both)
    assertEquals(false, JarDescriptor.read(both)?.isPaperPlugin)
    JarDescriptor.giveBukkitForm(both)

    val modern = jar(BUKKIT, "$PAPER\nloader: a.Loader")
    assertThrows(IOException::class.java) { JarDescriptor.giveBukkitForm(modern) }
    assertEquals(true, JarDescriptor.read(modern)?.isPaperPlugin)
  }

  @Test
  fun `what is no jar has nobody in it`() {
    assertNull(JarDescriptor.read(File(dir, "none.jar")))
    assertNull(JarDescriptor.read(File(dir, "garbage.jar").apply { writeText("not a zip") }))
  }

  private companion object {
    const val NAMESPACE = "paperweight-mappings-namespace"
    const val BUKKIT = "name: My Lib\nmain: a.B\nversion: 1\napi-version: '1.21'"
    const val PAPER = "name: My_Lib\nmain: a.B\nversion: 1\napi-version: '1.21'"
  }
}
