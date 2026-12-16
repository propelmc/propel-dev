package dev.propelmc.cli.config

import dev.propelmc.cli.testing.jarBytes
import dev.propelmc.cli.testing.writeJar
import java.io.File
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/** What [PluginDescriptor] reads from a jar, which has to be what Paper reads from it. */
class PluginDescriptorTest {

  @TempDir lateinit var dir: File

  private fun read(vararg entries: Pair<String, String>) =
      PluginDescriptor.read(writeJar(File(dir, "plugin.jar"), *entries).toPath())

  private fun bukkit(yml: String) = read("plugin.yml" to yml)!!

  @Test
  fun `reads what a plugin yml says about the start`() {
    // TrainCarts', without what is not about this.
    val trainCarts =
        bukkit(
            """
            name: Train_Carts
            version: '2.0.1-SNAPSHOT'
            api-version: 1.13
            softdepend: [BKCommonLib, MinecartManiaCore, SignLink, My_Worlds, LightAPI, Vault, WorldEdit]
            classdepend: [TAB]
            main: com.bergerkiller.bukkit.tc.Preloader
            preloader:
                commands: [train, cart, savedtrain]
                depend:
                    BKCommonLib: https://www.spigotmc.org/resources/bkcommonlib.39590/
            """
                .trimIndent()
        )

    assertEquals(
        PluginDescriptor(
            name = "Train_Carts",
            softdepend =
                listOf(
                    "BKCommonLib",
                    "MinecartManiaCore",
                    "SignLink",
                    "My_Worlds",
                    "LightAPI",
                    "Vault",
                    "WorldEdit",
                ),
        ),
        trainCarts,
    )
  }

  @Test
  fun `reads the rest of it, with the names as Bukkit has them`() {
    val descriptor =
        bukkit(
            "name: My Lib\nprovides: [Old Lib]\ndepend: [Vault]\nloadbefore: [Shop]\nload: startup"
        )

    assertEquals("My_Lib", descriptor.name)
    assertEquals(listOf("Old_Lib"), descriptor.provides)
    assertEquals(listOf("Vault"), descriptor.depend)
    assertEquals(listOf("Shop"), descriptor.loadbefore)
    assertTrue(descriptor.startsEarly)
    assertFalse(descriptor.isPaperPlugin)
  }

  @Test
  fun `of two descriptors, only Paper's counts, as it does for Paper`() {
    val descriptor =
        read(
            "plugin.yml" to "name: Old\nsoftdepend: [Vault]\nload: POSTWORLD",
            "paper-plugin.yml" to
                """
                name: BKCommonLib
                load: STARTUP
                dependencies:
                  server:
                    LuckPerms:
                      load: BEFORE
                      required: false
                    ProtocolLib:
                      required: true
                    Bare:
                    Shop:
                      load: after
                      required: false
                    Core:
                      load: AFTER
                  bootstrap:
                    LuckPerms:
                      required: true
                    Boot:
                      required: false
                """
                    .trimIndent(),
        )!!

    assertEquals("BKCommonLib", descriptor.name)
    assertTrue(descriptor.isPaperPlugin)
    assertTrue(descriptor.startsEarly)
    assertEquals(listOf("LuckPerms", "ProtocolLib", "Bare", "Core"), descriptor.depend)
    assertEquals(listOf("Boot"), descriptor.softdepend)
    assertEquals(listOf("Shop"), descriptor.loadbefore)
  }

  @Test
  fun `knows the dependencies that Paper's had at first`() {
    val descriptor =
        read(
            "paper-plugin.yml" to
                "name: A\ndependencies:\n  - name: Vault\n    required: false\n  - name: Core\n"
        )!!

    assertEquals(listOf("Core"), descriptor.depend)
    assertEquals(listOf("Vault"), descriptor.softdepend)
  }

  @Test
  fun `a Paper plugin's bootstrapper changes nothing, and its loader may download`() {
    assertTrue(read("paper-plugin.yml" to "name: A\nbootstrapper: a.Boot")!!.isPaperPlugin)
    assertFalse(read("paper-plugin.yml" to "name: A\nbootstrapper: a.Boot")!!.downloads)
    assertTrue(read("paper-plugin.yml" to "name: A\nloader: a.Loader")!!.downloads)
    assertFalse(bukkit("name: A\nloader: a.Loader").downloads, "which Bukkit does not know")
  }

  @Test
  fun `sees who downloads something, with the server's help or without`() {
    val yml = "plugin.yml" to "name: A"
    val address = "\u0000\u0001\u0000 https://repo1.maven.org/maven2/\u0001"
    assertTrue(bukkit("name: A\nlibraries: ['com.h2database:h2:2.1.214']").downloads)
    assertFalse(bukkit("name: A\nlibraries: []").downloads)
    assertTrue(read(yml, "a/Repositories.class" to address)!!.downloads)
    val client = "https://launchermeta.mojang.com/mc/game/version_manifest.json"
    assertFalse(read(yml, "a/MojangIO.class" to client)!!.downloads, "BKCommonLib can do without")
    val inner = String(jarBytes("b/Repository.class" to address), Charsets.ISO_8859_1)
    assertTrue(read(yml, "luckperms-bukkit.jarinjar" to inner)!!.downloads, "LuckPerms has it so")
    val other = String(jarBytes("b/B.class" to "other"), Charsets.ISO_8859_1)
    assertFalse(read(yml, "README.txt" to address, "a.jar" to other)!!.downloads)
  }

  @Test
  fun `knows a jar that is compiled against Mojang's names`() {
    val yml = "plugin.yml" to "name: A"
    fun manifest(line: String) = "META-INF/MANIFEST.MF" to "Manifest-Version: 1.0\r\n$line\r\n"
    val mapped = read(manifest("paperweight-mappings-namespace: mojang"), yml)!!
    assertTrue(mapped.isMojangMapped)
    assertFalse(read(manifest("paperweight-mappings-namespace: spigot"), yml)!!.isMojangMapped)
    assertFalse(read(yml)!!.isMojangMapped)
  }

  @Test
  fun `what cannot be read is no plugin that anybody could tell of`() {
    assertNull(read("a/A.class" to ""))
    assertNull(read("plugin.yml" to "main: a.A"), "without a name")
    assertNull(read("plugin.yml" to "just a text"))
    assertNull(read("plugin.yml" to "name: !!java.net.URL ['http://a']"), "a tag")
    assertNull(read("plugin.yml" to "name: 'A"))
    assertNull(read("plugin.yml" to "name: ../A"), "no name that Bukkit takes")
    assertNull(read("plugin.yml" to "name: A\n" + "#".repeat(1 shl 20)), "nobody's descriptor")
    assertNull(read("plugin.yml" to "name: A", "paper-plugin.yml" to "just a text"))
    val garbage = File(dir, "garbage.jar").apply { writeText("not a zip") }
    assertNull(PluginDescriptor.read(garbage.toPath()))
    assertNull(PluginDescriptor.read(dir.toPath().resolve("missing.jar")))
  }

  @Test
  fun `a file is read once for each of its versions`() {
    val descriptors = PluginDescriptors()
    val jar = writeJar(File(dir, "a.jar"), "plugin.yml" to "name: A").toPath()
    val first = descriptors.of(jar)
    assertEquals("A", first!!.name)
    assertSame(first, descriptors.of(jar))
    writeJar(jar.toFile(), "plugin.yml" to "name: Another")
    assertEquals("Another", descriptors.of(jar)!!.name)
    jar.toFile().delete()
    assertNull(descriptors.of(jar))
    assertNull(descriptors.of(dir.toPath()))
  }
}
