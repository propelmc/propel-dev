package dev.propelmc.cli.server

import dev.propelmc.cli.config.ModeSelection
import dev.propelmc.cli.config.PropelTomlReader
import dev.propelmc.cli.config.ReloadMode
import dev.propelmc.cli.config.SnapshotTuning
import dev.propelmc.cli.propel.Blob
import dev.propelmc.cli.propel.PropelApiException
import dev.propelmc.cli.propel.PropelClient
import dev.propelmc.cli.testing.FakePropelHost
import dev.propelmc.cli.testing.FakePropelHost.Problem
import dev.propelmc.cli.testing.jarBytes
import dev.propelmc.cli.testing.shopMetadata
import dev.propelmc.cli.testing.testJars
import dev.propelmc.cli.testing.writeJar
import java.io.File
import java.nio.file.Path
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/**
 * A bottom layer in which plugins download what they need. What else it does: [BaseSnapshotsTest].
 */
class DownloadingLayerTest {

  @TempDir lateinit var project: File
  @TempDir lateinit var cacheDir: Path
  private val host = FakePropelHost()
  private val client: PropelClient = host.client()
  private val dynamic = ModeSelection(ReloadMode.DYNAMIC, null, instant = true)
  private val snapshots by lazy { snapshots() }

  @BeforeEach
  fun setUp() {
    writeJar(File(project, "libs/Lib.jar"), "plugin.yml" to "name: Lib")
  }

  @AfterEach
  fun tearDown() {
    client.close()
    host.close()
  }

  private fun snapshots() =
      BaseSnapshots(
          project.toPath(),
          testJars,
          DevCache(cacheDir),
          SnapshotTuning(),
          LayerPolicy.ALWAYS,
      )

  private fun builder() =
      Builder(
          "builder",
          isBeside = false,
          capacityMs = 0,
          readyMs = 2_000,
          connectMs = 500,
          installMs = 2_000,
      )

  private fun recipe() = checkNotNull(PropelTomlReader.readProject(project))

  private fun prepare(snapshots: BaseSnapshots = this.snapshots): Prepared =
      snapshots.prepare(client, recipe(), shopMetadata(), dynamic, builder()) {}

  private fun remembered() = snapshots.remembered(recipe(), shopMetadata(), dynamic).firstOrNull()

  /** That it was built as a whole, and [why]. */
  private fun assertWhole(why: String, prepared: Prepared) {
    assertFalse(prepared.base.isLayered)
    assertEquals(why, prepared.base.notLayered)
  }

  /** Has the project use a [version] of a plugin that downloads, beside its own Lib. */
  private fun usePerms(version: Int) = use("perms@$version", "name: Perms\nversion: $version")

  /** Has it use one that downloads and needs Money, which doesn't. */
  private fun usePermsWithMoney() {
    host.published["modrinth:money@1"] = "Money.jar" to jarBytes("plugin.yml" to "name: Money")
    use("perms@1", "name: Perms\nversion: 1\ndepend: [Money]", ", \"modrinth:money@1\"")
  }

  private fun use(plugin: String, yml: String, more: String = "") {
    val downloads = "a/Libraries.class" to "https://repo1.maven.org/maven2/"
    host.published["modrinth:$plugin"] = "Perms.jar" to jarBytes("plugin.yml" to yml, downloads)
    write("\"libs/Lib.jar\", \"modrinth:$plugin\"$more")
  }

  private fun write(plugins: String) =
      File(project, "propel.toml")
          .writeText("plugins = [$plugins]\n[server]\ntype = \"paper@26.3\"\neula = true\n")

  @Test
  fun `the companion is told whose jars to take out, and a session who has downloaded`() {
    usePermsWithMoney()
    assertEquals(setOf("Money", "Perms"), prepare().base.downloaded)
    assertTrue(prepare().base.isRemembered)
    assertEquals(setOf("Money", "Perms"), prepare().base.downloaded)

    val list = Blob.of("""["Money.jar","Perms.jar"]""".toByteArray()).sha256
    assertTrue(list in host.inputs.single(), host.inputs.single())
  }

  @Test
  fun `another version of one that downloads takes another bottom layer, and nobody else's does`() {
    usePerms(1)
    prepare()
    assertTrue("bake = true" in host.recipes.single(), host.recipes.single())
    assertFalse("Lib.jar" in host.recipes.single(), "it has no business where there is a network")

    writeJar(File(project, "libs/Lib.jar"), "plugin.yml" to "name: Lib\nversion: 2")
    assertTrue(prepare().base.isLayered)
    assertEquals(1, host.recipes.size)

    usePerms(2)
    assertNull(remembered())
    assertTrue(prepare().base.isLayered)
    assertEquals(2, host.recipes.size)
    assertEquals(host.recipes[0], host.recipes[1], "only what is in the jar is another")
    assertNotEquals(host.inputs[0], host.inputs[1])
  }

  @Test
  fun `one that could not download is the reason, for this session only`() {
    usePermsWithMoney()
    val log = "Nobody can start from this server, as this plugin did not run in it: Perms"
    val failed = Problem("boot_failed", "exited 1", """{"log_tail":["$log ","guest: bye"]}""")
    host.buildProblem = { failed.takeIf { _ -> "Lib.jar" !in it } }
    val why =
        "Perms did not run in the server that is there to download in\n" +
            "That is so without a connection to the internet, or if a plugin turns itself off. " +
            "The next session tries again\n" +
            "For a plugin that downloads nothing, set bake = false under [snapshot] in propel.toml"
    val whole = prepare()
    assertWhole(why, whole)
    assertEquals("exited 1", whole.base.notLayeredInFull)
    writeJar(File(project, "libs/Lib.jar"), "plugin.yml" to "name: Lib\nversion: 2")
    assertFalse(prepare().base.isLayered)
    assertEquals(3, host.recipes.size, "it was not tried again for another version of Lib")

    host.buildProblem = { null }
    assertTrue(prepare(snapshots()).base.isLayered)
  }

  @Test
  fun `where nobody knows that it was a plugin, Propel says what it was`() {
    usePermsWithMoney()
    val log = """{"log_tail":["paper: something about Perms"]}"""
    val failed = Problem("boot_failed", "exited 137: set a larger memory_mib", log)
    host.buildProblem = { failed.takeIf { _ -> "Lib.jar" !in it } }
    val why =
        "the server in which Money, Perms can download failed\n" +
            "exited 137: set a larger memory_mib\nThe next session tries again\n" +
            "For a plugin that downloads nothing, set bake = false under [snapshot] in propel.toml"
    val whole = prepare()
    assertWhole(why, whole)
    assertNull(whole.base.notLayeredInFull, "it is said already")
  }

  @Test
  fun `what goes wrong with any server is no reason to build it as a whole`() {
    write("\"libs/Lib.jar\"")
    host.buildProblem = { Problem("boot_failed", "exited 1") }
    assertThrows(PropelApiException::class.java) { prepare() }
    usePerms(1)
    host.buildProblem = { Problem("download_failed", "no Paper") }
    assertThrows(PropelApiException::class.java) { prepare() }
    host.buildProblem = { Problem("boot_failed", "heap is full", """{"lacked_memory":true}""") }
    assertThrows(PropelApiException::class.java) { prepare() }
    assertEquals(3, host.recipes.size)
  }
}
