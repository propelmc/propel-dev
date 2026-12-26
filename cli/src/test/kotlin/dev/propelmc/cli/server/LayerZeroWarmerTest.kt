package dev.propelmc.cli.server

import dev.propelmc.cli.commands.StarterRecipe
import dev.propelmc.cli.config.ModeSelection
import dev.propelmc.cli.config.PropelToml
import dev.propelmc.cli.config.PropelTomlReader
import dev.propelmc.cli.config.ReloadMode
import dev.propelmc.cli.config.ServerSource
import dev.propelmc.cli.config.SnapshotTuning
import dev.propelmc.cli.propel.PropelApiException
import dev.propelmc.cli.testing.FakePropelHost
import dev.propelmc.cli.testing.FakePropelHost.Problem
import dev.propelmc.cli.testing.shopMetadata
import dev.propelmc.cli.testing.testJars
import dev.propelmc.cli.testing.writeJar
import java.io.File
import java.nio.file.Path
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class LayerZeroWarmerTest {

  @TempDir lateinit var project: File
  @TempDir lateinit var cacheDir: Path
  private val host = FakePropelHost()
  private val client = host.client()
  private val tuning = SnapshotTuning()

  @AfterEach
  fun tearDown() {
    client.close()
    host.close()
  }

  private fun write(path: String, text: String) =
      File(project, path).apply { parentFile.mkdirs() }.writeText(text)

  private fun recipe(text: String = SERVER): PropelToml = PropelTomlReader.read(text)

  private fun warmer(cache: DevCache = DevCache(cacheDir)) =
      LayerZeroWarmer(project.toPath(), testJars, cache, tuning)

  private fun warm(
      recipe: PropelToml = recipe(),
      warmer: LayerZeroWarmer = warmer(),
      onProgress: (String) -> Unit = {},
  ) = warmer.warm(client, warmer.order(recipe, lock = null)) { onProgress(it.phase) }

  @Test
  fun `the first time it is built, and then it is there`() {
    val phases = mutableListOf<String>()
    val built = warm { phases += it }
    assertFalse(built.alreadyWarm)
    assertEquals("snp_1", built.snapshot.id)
    assertEquals(listOf("boot"), phases)

    host.forgetCalls()
    val found = warm()
    assertTrue(found.alreadyWarm)
    assertEquals("snp_1", found.snapshot.id)
    assertEquals(listOf("GET /v1/snapshots/snp_1"), host.calls, "nobody looks for a newer Paper")
  }

  @Test
  fun `one that expired is built again`() {
    warm()
    host.expire("snp_1")
    val again = warm()
    assertFalse(again.alreadyWarm)
    assertEquals("snp_2", again.snapshot.id)
  }

  @Test
  fun `on request Propel is asked whatever is there, and may still have nothing to build`() {
    warm()
    val again = warm(warmer = warmer(DevCache(cacheDir).withoutSnapshots()))
    assertEquals(2, host.recipes.size)
    assertTrue(again.alreadyWarm)
  }

  @Test
  fun `one that another machine's cache knows is found by Propel itself`() {
    warm()
    File(cacheDir.toFile(), "snapshots.json").delete()
    assertTrue(warm().alreadyWarm)
  }

  @Test
  fun `what fails is told, and not remembered`() {
    host.buildProblem = { Problem("capacity_exhausted", "no memory") }
    assertTrue(assertThrows(PropelApiException::class.java) { warm() }.isCapacityExhausted)
    host.buildProblem = { null }
    assertFalse(warm().alreadyWarm)
  }

  // ── What a session looks for ────────────────────────────────────────

  @Test
  fun `a session finds it, whatever its plugins are`() {
    write("ops.json", "[]")
    write("stats.yml", "enabled: false")
    write("propel.lock", "version = 1\n[server]\nbuild = 273\n[[plugins]]\nproject = \"lib\"\n")
    writeJar(File(project, "libs/Lib.jar"), "plugin.yml" to "name: Lib\nload: STARTUP")
    writeJar(File(project, "libs/Shop.jar"), "plugin.yml" to "name: Shop")
    val project = this.project.toPath()
    val recipe =
        recipe(
            """
            name = "shop"
            plugins = ["libs/Lib.jar", "libs/Shop.jar"]

            $SERVER
            [server.properties]
            view-distance = 6
            level-name = "arena"
            difficulty = "hard"

            [[files]]
            src = "stats.yml"
            dest = "plugins/bStats/config.yml"

            [[files]]
            src = "ops.json"
            dest = "whitelist.json"

            [snapshot]
            warmup_join = false
            """
                .trimIndent()
        )
    val warmer = warmer()
    warmer.warm(client, warmer.order(recipe, ProjectServers.lockOf(project)))

    val prepared =
        BaseSnapshots(project, testJars, DevCache(cacheDir), tuning, LayerPolicy.ON_WARM)
            .prepare(
                client,
                recipe,
                shopMetadata(),
                ModeSelection(ReloadMode.DYNAMIC, null, instant = true),
                Builder("builder", isBeside = false, 0, 2_000, connectMs = 500, installMs = 2_000),
            )
    assertTrue(prepared.base.isLayered)
    assertEquals(1, host.recipes.size, "layer 0 was there")
    assertTrue("build = 273" in host.locks.single())
    assertFalse("lib" in host.locks.single())
  }

  @Test
  fun `the starter recipe is the same one before and after it has been written`() {
    val before = StarterRecipe.recipe(ServerSource.Managed("26.3"), eula = true)
    val after = recipe(StarterRecipe.text(ServerSource.Managed("26.3"), eula = true))
    assertEquals(digest(before), digest(after))
    assertNotEquals(
        digest(before),
        digest(StarterRecipe.recipe(ServerSource.Managed("1.21.11"), eula = true)),
    )
  }

  private fun digest(recipe: PropelToml) = warmer().order(recipe, lock = null).digest

  // ── What there is no such server for ────────────────────────────────

  private fun assertRefused(reason: String, recipe: PropelToml, isAboutEula: Boolean = false) {
    val refusal =
        assertThrows(WarmRefusedException::class.java) { warmer().order(recipe, lock = null) }
    assertEquals(reason, refusal.message)
    assertEquals(isAboutEula, refusal.isAboutEula)
    assertTrue(host.calls.isEmpty(), host.calls.toString())
  }

  @Test
  fun `without an accepted EULA nothing is asked for`() {
    val refused = SERVER.replace("true", "false")
    val reason = "the Minecraft EULA is not accepted"
    assertRefused(reason, recipe(refused), isAboutEula = true)
    val silent = recipe().run { copy(server = server.copy(eula = null)) }
    assertRefused(reason, silent, isAboutEula = true)
  }

  @Test
  fun `a server that no other project could share is refused`() {
    for ((recipe, reason) in
        mapOf(
            SERVER.replace("paper@", "folia@") to "folia cannot load a plugin late",
            SERVER.replace("paper@", "fabric@") to "fabric cannot load a plugin late",
            "[server]\ntype = \"velocity@3.4.0\"\n" to "velocity cannot load a plugin late",
            SERVER.replace("type = \"paper@26.3\"", "type = \"paper\"\njar = \"server.jar\"") to
                "the server's jar is the project's own",
            "$SERVER[snapshot]\nbake = true\n" to
                "propel.toml asks for a first start (snapshot.bake)",
            "$SERVER[snapshot]\nlayers = false\n" to
                "propel.toml wants no layers (snapshot.layers)",
            "$SERVER[snapshot]\nsettle = \"1s\"\n" to
                "[snapshot] in propel.toml says how the server starts",
            "$SERVER[[files]]\nsrc = \"a.jar\"\ndest = \"plugins/a.jar\"\n" to
                "propel.toml copies a plugin's jar into plugins/",
        )) {
      assertRefused(reason, recipe(recipe))
    }
  }

  @Test
  fun `a file that the server needs has to be there`() {
    val recipe = recipe("$SERVER[[files]]\nsrc = \"ops.json\"\ndest = \"ops.json\"\n")
    assertThrows(LocalInputException::class.java) { warmer().order(recipe, lock = null) }
  }

  private companion object {
    const val SERVER = "[server]\ntype = \"paper@26.3\"\neula = true\n"
  }
}
