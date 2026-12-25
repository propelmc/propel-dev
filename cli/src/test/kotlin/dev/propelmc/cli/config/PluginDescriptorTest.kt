package dev.propelmc.cli.config

import dev.propelmc.cli.testing.writeJar
import java.io.File
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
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
            main = "com.bergerkiller.bukkit.tc.Preloader",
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
                depend: [NotPapers]
                softdepend: [NotPapers]
                loadbefore: [NotPapers]
                dependencies:
                  server:
                    LuckPerms:
                      load: BEFORE
                      required: false
                    ProtocolLib:
                      required: true
                      join-classpath: false
                    Skipped:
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
    // Paper has its classes from all of them, whenever they load, so it needs them to be there.
    assertEquals(listOf("ProtocolLib", "Core", "LuckPerms"), descriptor.depend)
    assertEquals(listOf("LuckPerms", "Shop", "Boot"), descriptor.softdepend)
    assertEquals(listOf("Shop", "Core"), descriptor.loadbefore)
  }

  @Test
  fun `a Paper plugin that has a plugin yml as well is one of Bukkit's to a running server`() {
    val bukkits = "plugin.yml" to "$LIB\nsoftdepend: [Vault]"
    val both = read(bukkits, "paper-plugin.yml" to LIB)!!
    assertTrue(both.isPaperPlugin)
    val running = both.whenRunning!!
    assertFalse(running.isPaperPlugin)
    assertEquals(listOf("Vault"), running.softdepend)

    val plain = bukkit("name: Lib")
    assertEquals(plain, plain.whenRunning)
  }

  @Test
  fun `but not if that would leave a part of it out, or is of another one`() {
    val bukkits = "plugin.yml" to LIB
    for (part in listOf("bootstrapper: a.Boot", "loader: a.Loader")) {
      assertNull(read(bukkits, "paper-plugin.yml" to "$LIB\n$part")!!.whenRunning, part)
    }
    val paper = "paper-plugin.yml" to LIB
    assertNotNull(read(bukkits, paper)!!.whenRunning)
    assertNull(read(paper)!!.whenRunning, "there is none")
    val others =
        listOf(
            LIB.replace("Lib", "Old"),
            LIB.replace("a.Main", "a.ForSpigot"),
            LIB.replace("api-version: '1.21'", ""),
            LIB.replace("version: 1\n", ""),
            "$LIB\ncommands: [a]",
            "$LIB\ndepend: Vault",
            "$LIB\nauthors: Steve",
            "$LIB\nload: STARTUP",
            "$LIB\nlibraries: ['a:b:1']",
            "$LIB\ndepend: [Vault]",
            "- a list",
            "name: [Lib",
        )
    for (yml in others) {
      val read = read("plugin.yml" to yml, paper)!!
      assertEquals("Lib", read.name, "which Paper never reads")
      assertNull(read.whenRunning, yml)
    }
  }

  @Test
  fun `it keeps the order that Paper would have minded, and needs nobody for it`() {
    val paper =
        "$LIB\ndependencies:\n  server:\n    Vault: {load: BEFORE}\n" +
            "    Chat: {load: BEFORE, required: false}\n    Shop: {load: AFTER, required: false}\n"
    val running =
        read("plugin.yml" to "$LIB\nsoftdepend: [Core]", "paper-plugin.yml" to paper)!!
            .whenRunning!!
    assertEquals(emptyList<String>(), running.depend)
    assertEquals(listOf("Core", "Vault", "Chat"), running.softdepend)
    assertEquals(listOf("Shop"), running.loadbefore)
  }

  @Test
  fun `knows the dependencies that Paper's had at first`() {
    val descriptor =
        read(
            "paper-plugin.yml" to
                "name: A\ndependencies:\n  - name: Vault\n  - name: Core\n    required: true\n"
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
    assertTrue(bukkit("name: A\npaper-plugin-loader: a.Loader").downloads, "but Paper knows this")
    val notPapers = "name: A\npaper-plugin-loader: a.Loader"
    assertFalse(read("paper-plugin.yml" to notPapers)!!.downloads)
  }

  @Test
  fun `sees for whom Paper downloads libraries`() {
    assertTrue(bukkit("name: A\nlibraries: ['com.h2database:h2:2.1.214']").downloads)
    assertFalse(bukkit("name: A\nlibraries: []").downloads)
  }

  @Test
  fun `knows a jar that is compiled against Mojang's names`() {
    val yml = "plugin.yml" to "name: A"
    fun manifest(line: String) = "META-INF/MANIFEST.MF" to "Manifest-Version: 1.0\r\n$line\r\n"
    val mapped = read(manifest("paperweight-mappings-namespace: mojang"), yml)!!
    assertTrue(mapped.isMojangMapped)
    val withYarn = read(manifest("paperweight-mappings-namespace: mojang+yarn"), yml)!!
    assertTrue(withYarn.isMojangMapped)
    assertFalse(read(manifest("paperweight-mappings-namespace: spigot"), yml)!!.isMojangMapped)
    assertFalse(read(yml)!!.isMojangMapped)
    assertTrue(read("paper-plugin.yml" to "name: A")!!.isMojangMapped, "as Paper takes it")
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
  fun `a jar that was changed after somebody signed it is read all the same`() {
    // Signed with jarsigner, and given another plugin.yml then.
    val jar =
        File(checkNotNull(javaClass.getResource("/fixtures/jars/stale-signature.jar")).toURI())
    assertEquals("Shaded", PluginDescriptor.read(jar.toPath())?.name)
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

  private companion object {
    /** What every descriptor has that is for both servers. */
    const val LIB = "name: Lib\nmain: a.Main\nversion: 1\napi-version: '1.21'"
  }
}
