package dev.propelmc.cli.server

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.jar.JarEntry
import java.util.jar.JarInputStream
import java.util.jar.JarOutputStream
import java.util.jar.Manifest
import java.util.zip.ZipInputStream
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class CompanionJarRewriterTest {

  // ── injectDepends (string transform) ────────────────────────────────

  @Test
  fun `injectDepends appends depend list when none existed`() {
    val original =
        """
        name: PropelDev
        main: dev.propelmc.companion.PropelDevCompanionPlugin
        version: 1.0
        load: POSTWORLD
        """
            .trimIndent()
    val result =
        CompanionJarRewriter.injectDepends(
            original,
            listOf("WorldGuard", "Vault"),
            emptyList(),
        )
    assertTrue(result.contains("depend: [WorldGuard, Vault]"))
    assertFalse(result.contains("softdepend"))
  }

  @Test
  fun `injectDepends appends softdepend list when none existed`() {
    val original = "name: PropelDev\nmain: x\nversion: 1.0\nload: POSTWORLD"
    val result = CompanionJarRewriter.injectDepends(original, emptyList(), listOf("PlaceholderAPI"))
    assertTrue(result.contains("softdepend: [PlaceholderAPI]"))
    assertFalse(result.contains("\ndepend:"))
  }

  @Test
  fun `injectDepends omits both when both empty`() {
    val original = "name: PropelDev\nmain: x\nversion: 1.0"
    val result = CompanionJarRewriter.injectDepends(original, emptyList(), emptyList())
    assertFalse(result.contains("depend"))
  }

  @Test
  fun `injectDepends is idempotent (replaces existing values)`() {
    val original =
        """
        name: PropelDev
        main: x
        version: 1.0
        depend: [OldDep]
        softdepend: [OldSoft]
        """
            .trimIndent()
    val result =
        CompanionJarRewriter.injectDepends(
            original,
            listOf("NewDep"),
            listOf("NewSoft"),
        )
    assertTrue(result.contains("depend: [NewDep]"))
    assertTrue(result.contains("softdepend: [NewSoft]"))
    assertFalse(result.contains("OldDep"))
    assertFalse(result.contains("OldSoft"))
  }

  @Test
  fun `injectDepends preserves all unrelated lines`() {
    val original =
        """
        name: PropelDev
        main: dev.propelmc.companion.PropelDevCompanionPlugin
        version: ${'$'}{version}
        api-version: '1.18'
        description: Some description
        load: POSTWORLD
        """
            .trimIndent()
    val result = CompanionJarRewriter.injectDepends(original, listOf("X"), emptyList())
    assertTrue(result.contains("name: PropelDev"))
    assertTrue(result.contains("main: dev.propelmc.companion.PropelDevCompanionPlugin"))
    assertTrue(result.contains("api-version: '1.18'"))
    assertTrue(result.contains("description: Some description"))
    assertTrue(result.contains("load: POSTWORLD"))
  }

  // ── rewrite (the whole jar) ─────────────────────────────────────────

  private fun jar(vararg entries: Pair<String, String>, manifest: Manifest? = null): ByteArray {
    val bytes = ByteArrayOutputStream()
    val out = if (manifest == null) JarOutputStream(bytes) else JarOutputStream(bytes, manifest)
    out.use { jar ->
      for ((name, text) in entries) {
        jar.putNextEntry(JarEntry(name))
        jar.write(text.toByteArray())
        jar.closeEntry()
      }
    }
    return bytes.toByteArray()
  }

  private fun entries(jar: ByteArray): Map<String, String> =
      ZipInputStream(ByteArrayInputStream(jar)).use { zip ->
        generateSequence { zip.nextEntry }
            .associate { it.name to zip.readBytes().toString(Charsets.UTF_8) }
      }

  private val companion =
      jar("plugin.yml" to "name: PropelDev\nmain: x\n", "dev/propelmc/A.class" to "hello")

  @Test
  fun `rewrite changes plugin yml and nothing else`() {
    val rewritten =
        CompanionJarRewriter.rewrite(companion, listOf("WorldGuard"), listOf("PlaceholderAPI"))

    assertEquals(
        mapOf(
            "plugin.yml" to
                "name: PropelDev\nmain: x\ndepend: [WorldGuard]\nsoftdepend: [PlaceholderAPI]\n",
            "dev/propelmc/A.class" to "hello",
        ),
        entries(rewritten),
    )
  }

  @Test
  fun `rewrite keeps the manifest, which tells Paper not to remap the jar`() {
    val manifest =
        Manifest().apply {
          mainAttributes.putValue("Manifest-Version", "1.0")
          mainAttributes.putValue("paperweight-mappings-namespace", "mojang")
        }
    val original = jar("plugin.yml" to "name: PropelDev\n", manifest = manifest)

    val rewritten = CompanionJarRewriter.rewrite(original, emptyList(), emptyList())

    val kept = JarInputStream(ByteArrayInputStream(rewritten)).use { it.manifest }
    assertEquals("mojang", kept.mainAttributes.getValue("paperweight-mappings-namespace"))
  }

  @Test
  fun `the same inputs are the same bytes, and other dependencies are others`() {
    fun rewrite(vararg depend: String) =
        CompanionJarRewriter.rewrite(companion, depend.toList(), emptyList())

    val first = rewrite("A")
    // Zip stores times in steps of two seconds: a clock that leaked in would show by now.
    Thread.sleep(2_100)
    assertArrayEquals(first, rewrite("A"))
    assertArrayEquals(first, CompanionJarRewriter.rewrite(first, listOf("A"), emptyList()))
    assertFalse(first.contentEquals(rewrite("B")))
  }

  @Test
  fun `a jar without plugin yml is no companion`() {
    assertThrows(IllegalArgumentException::class.java) {
      CompanionJarRewriter.rewrite(jar("a" to "b"), emptyList(), emptyList())
    }
  }

  @Test
  fun `the CLI carries a companion that can be rewritten, and an agent`() {
    fun embedded(name: String) =
        checkNotNull(javaClass.getResourceAsStream("/$name")) { "$name is not embedded" }
            .use { it.readBytes() }

    val rewritten =
        CompanionJarRewriter.rewrite(
            embedded("propel-dev-companion.bin"),
            listOf("Vault"),
            emptyList(),
        )
    val yml = entries(rewritten).getValue("plugin.yml")
    assertTrue(yml.contains("main: dev.propelmc.companion.PropelDevCompanionPlugin"), yml)
    assertTrue(yml.contains("depend: [Vault]"), yml)

    val agent = JarInputStream(ByteArrayInputStream(embedded("propel-dev-agent.bin")))
    assertEquals(
        "dev.propelmc.agent.PropelDevAgent",
        agent.use { it.manifest.mainAttributes.getValue("Premain-Class") },
    )
  }
}
