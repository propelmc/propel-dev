package dev.propelmc.cli.config

import dev.propelmc.cli.gradle.ProjectMetadata
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class RecipeSynthesizerTest {

  private class FakeJars(
      val directories: Map<String, List<String>> = emptyMap(),
      val names: Map<String, String> = emptyMap(),
  ) : LocalJars {
    override fun inDirectory(path: String) = directories[path]

    override fun pluginName(path: String) = names[path]
  }

  private val metadata =
      ProjectMetadata(
          jarPath = "build/libs/shop-1.0.0.jar",
          paperApiVersion = "26.3",
          mainClass = "com.acme.shop.Shop",
          pluginName = "Shop",
          projectDir = "/p",
          version = "1.0.0",
      )
  private val dynamic = ModeSelection(ReloadMode.DYNAMIC, null, instant = true)
  private val native = ModeSelection(ReloadMode.NATIVE, "reason", instant = true)
  private val bare = native.copy(instant = false)

  private val paper = ServerSpec("paper", ServerSource.Managed("26.3"), eula = true)
  private val companion = PluginSource.Path(".propel/session/propel-dev-companion.jar")
  private val luckperms = PluginSource.Modrinth("luckperms", "5.5.71")

  /** A recipe with something of its own in every section. */
  private val full =
      PropelToml(
          schema = 1,
          name = "shop",
          server =
              paper.copy(
                  properties =
                      mapOf(
                          "motd" to "Shop",
                          "level-name" to "market",
                          "level-seed" to "42",
                          "level-type" to "minecraft:normal",
                      )
              ),
          plugins = listOf(luckperms, PluginSource.Path("build/libs/shop-1.0.0.jar")),
          files = listOf(FileCopy("config.yml", "plugins/Shop/config.yml")),
          world = "fixtures/world",
          vm = VmSpec(memoryMib = 4096, vcpus = 4),
          java = JavaSpec("2G", listOf("-Da=b")),
          network = NetworkSpec(listOf(8123), "nat", listOf("1.1.1.1")),
          snapshot = SnapshotSpec(warmup = listOf(Warmup("lp sync")), settle = HumanDuration(1)),
      )

  private fun synthesize(
      recipe: PropelToml = PropelToml(paper),
      selection: ModeSelection = dynamic,
      jars: LocalJars = FakeJars(),
      metadata: ProjectMetadata = this.metadata,
  ) = RecipeSynthesizer(jars).synthesize(recipe, metadata, selection)

  // ── The whole recipe ────────────────────────────────────────────────

  @Test
  fun `a dynamic session adds what it needs and keeps the rest`() {
    val warmup =
        Warmup(
            "propeldev warmup-world",
            "World warmup (done|failed)",
            HumanDuration(30_000),
        )
    assertEquals(
        full.copy(
            name = null,
            server =
                full.server.copy(
                    properties =
                        mapOf(
                            "motd" to "Shop",
                            "level-name" to "_propel_void",
                            "level-seed" to "42",
                            "level-type" to "minecraft:flat",
                            "generator-settings" to
                                """{"layers":[],"biome":"minecraft:the_void","structure_overrides":[]}""",
                        )
                ),
            plugins = listOf(luckperms, companion),
            files =
                full.files +
                    FileCopy(
                        ".propel/session/propel-dev-agent.jar",
                        ".propel-dev/propel-dev-agent.jar",
                    ),
            world = null,
            java =
                JavaSpec(
                    "2G",
                    listOf(
                        "-Da=b",
                        "-javaagent:/srv/server/.propel-dev/propel-dev-agent.jar=com.acme",
                    ),
                ),
            network = full.network.copy(ports = listOf(8123, 7173)),
            snapshot = full.snapshot.copy(warmup = full.snapshot.warmup + warmup),
        ),
        synthesize(full).recipe,
    )
  }

  @Test
  fun `without a seed, the nether and the end still get the same one every time`() {
    assertEquals("propel-dev", synthesize().recipe.server.properties["level-seed"])
    assertNull(synthesize(selection = native).recipe.server.properties["level-seed"])
  }

  @Test
  fun `the world the recipe describes becomes the dev world`() {
    assertEquals(
        DevWorld(
            name = "market",
            seedPath = "fixtures/world",
            generation = mapOf("level-seed" to "42", "level-type" to "minecraft:normal"),
        ),
        synthesize(full).devWorld,
    )
    assertEquals(DevWorld("world", null, emptyMap()), synthesize().devWorld)
  }

  @Test
  fun `the project's recipe is left as it was and the result is the same every time`() {
    val before = PropelTomlWriter.write(full)
    val first = synthesize(full)

    assertEquals(first, synthesize(full))
    assertEquals(before, PropelTomlWriter.write(full))
  }

  @Test
  fun `Propel can read the result`() {
    for (selection in listOf(dynamic, native, bare)) {
      val recipe = synthesize(full, selection).recipe
      assertEquals(recipe, PropelTomlReader.read(PropelTomlWriter.write(recipe)))
    }
  }

  // ── The project's own plugin ────────────────────────────────────────

  private fun pluginsFor(vararg sources: String, jars: LocalJars = FakeJars()): List<String> =
      synthesize(PropelToml(paper, plugins = sources.map(PluginSource::Path)), jars = jars)
          .recipe
          .plugins
          .minus(companion)
          .map { (it as PluginSource.Path).path }

  @Test
  fun `the own plugin is taken out however its path is written`() {
    assertEquals(
        listOf("libs/Other.jar"),
        pluginsFor("./build//libs/shop-1.0.0.jar", "libs/Other.jar"),
    )
  }

  @Test
  fun `an older build of it is recognised by its name`() {
    val jars = FakeJars(names = mapOf("libs/shop-0.9.jar" to "Shop", "libs/Other.jar" to "Other"))
    assertEquals(
        listOf("libs/Other.jar"),
        pluginsFor("libs/shop-0.9.jar", "libs/Other.jar", jars = jars),
    )
  }

  @Test
  fun `a directory that holds it gives way to its other jars`() {
    val jars =
        FakeJars(
            directories =
                mapOf(
                    "build/libs" to
                        listOf("build/libs/shop-1.0.0.jar", "build/libs/shop-addon.jar"),
                    "libs" to listOf("libs/a.jar", "libs/b.jar"),
                )
        )
    assertEquals(
        listOf("build/libs/shop-addon.jar", "libs"),
        pluginsFor("build/libs", "libs", jars = jars),
        "a directory without it stays a directory",
    )
  }

  @Test
  fun `a directory of nothing else disappears`() {
    val jars = FakeJars(directories = mapOf("build/libs" to listOf("build/libs/shop-1.0.0.jar")))
    assertEquals(emptyList<String>(), pluginsFor("build/libs", jars = jars))
  }

  // ── The agent ───────────────────────────────────────────────────────

  @Test
  fun `the agent records everything when the main class says nothing`() {
    val args = synthesize(metadata = metadata.copy(mainClass = "Shop")).recipe.java.args
    assertEquals(listOf("-javaagent:/srv/server/.propel-dev/propel-dev-agent.jar"), args)
  }

  @Test
  fun `stripping the own plugin drops ready and user warmup expects so base boot cannot hang`() {
    val ciRecipe =
        full.copy(
            snapshot =
                SnapshotSpec(
                    ready = "log:Shop enabled",
                    warmup = listOf(Warmup("shop seed", expect = "seeded")),
                    settle = HumanDuration(1),
                )
        )
    val synthesized = synthesize(ciRecipe).recipe
    assertNull(synthesized.snapshot.ready)
    assertEquals(
        listOf(
            Warmup("shop seed", expect = null),
            Warmup(
                RecipeSynthesizer.WARMUP_COMMAND,
                RecipeSynthesizer.WARMUP_EXPECT,
                HumanDuration(30_000),
            ),
        ),
        synthesized.snapshot.warmup,
    )

    // When the recipe didn't list the own plugin at all, its ready and warmup expects stay intact.
    val withoutOwn = ciRecipe.copy(plugins = listOf(luckperms))
    val kept = synthesize(withoutOwn).recipe
    assertEquals("log:Shop enabled", kept.snapshot.ready)
    assertEquals("seeded", kept.snapshot.warmup.first().expect)
  }

  // ── The plugins it builds on ────────────────────────────────────────

  private val waits = "-Dpropel-dev.dependencies-wait=true"
  private val withDependency = metadata.copy(softdepend = listOf("LuckPerms"))

  @Test
  fun `the plugins it builds on wait, and so nobody waits for what they say`() {
    val recipe =
        full.copy(
            plugins = listOf(luckperms),
            snapshot =
                SnapshotSpec(
                    ready = "log:LuckPerms enabled",
                    warmup = listOf(Warmup("lp sync", expect = "synced")),
                ),
        )

    val synthesized = synthesize(recipe, metadata = withDependency).recipe

    assertTrue(waits in synthesized.java.args, synthesized.java.args.toString())
    assertTrue("-Da=b" in synthesized.java.args, "the project's own stay")
    assertTrue(luckperms in synthesized.plugins, "they are in the bake")
    assertEquals(true, synthesized.snapshot.bake, "which there has to be, also with a network")
    assertNull(synthesized.snapshot.ready)
    assertEquals(Warmup("lp sync", expect = null), synthesized.snapshot.warmup.first())
  }

  @Test
  fun `where nobody waits, the server is not told to`() {
    assertFalse(waits in synthesize(full).recipe.java.args, "it builds on none")
    assertNull(synthesize(full).recipe.snapshot.bake)
    val natively = synthesize(full, native, metadata = withDependency).recipe
    assertFalse(waits in natively.java.args, "they start with the server")
    assertEquals(full.snapshot, natively.snapshot)
  }

  @Test
  fun `a recipe that uses the companion port is refused with the reason`() {
    val recipe = PropelToml(paper, network = NetworkSpec(ports = listOf(7173)))
    val error = assertThrows(PropelTomlException::class.java) { synthesize(recipe) }
    assertTrue(error.problems.single().contains("7173"), error.message)
    assertTrue(error.problems.single().contains("companion"), error.message)
  }

  // ── Native ──────────────────────────────────────────────────────────

  @Test
  fun `a native session bakes the current jar and keeps the server's own world`() {
    val result = synthesize(full, native)

    assertNull(result.devWorld)
    assertEquals(
        listOf(luckperms, PluginSource.Path("build/libs/shop-1.0.0.jar"), companion),
        result.recipe.plugins,
    )
    assertEquals(full.server, result.recipe.server)
    assertEquals("fixtures/world", result.recipe.world)
    assertEquals(full.snapshot, result.recipe.snapshot)
    assertTrue(7173L in result.recipe.network.ports, "instant works in native mode too")
  }

  @Test
  fun `a server without the companion gets the plugin alone`() {
    val folia = full.copy(server = full.server.copy(software = "folia"))
    assertEquals(folia.copy(name = null), synthesize(folia, bare).recipe)
  }

  @Test
  fun `on Fabric the project is a mod`() {
    val own = PluginSource.Path("build/libs/shop-1.0.0.jar")
    val other = PluginSource.Modrinth("fabric-api", "1")
    val recipe = PropelToml(paper.copy(software = "fabric"), mods = listOf(own, other))

    val result = synthesize(recipe, bare).recipe

    assertEquals(listOf(other, own), result.mods)
    assertEquals(emptyList<PluginSource>(), result.plugins)
  }

  // ── Conflicts ───────────────────────────────────────────────────────

  @Test
  fun `a recipe with no room for the companion is refused with the reason`() {
    val fullHouse = PropelToml(paper, network = NetworkSpec(ports = (1L..19L).toList()))
    val error = assertThrows(PropelTomlException::class.java) { synthesize(fullHouse) }
    assertTrue(error.problems.single().contains("at most 19"), error.message)

    val taken = PropelToml(paper, files = listOf(FileCopy("a", ".propel-dev/propel-dev-agent.jar")))
    val duplicate = assertThrows(PropelTomlException::class.java) { synthesize(taken) }
    assertTrue(duplicate.problems.single().contains("duplicate"), duplicate.message)
    assertFalse(synthesize(fullHouse, bare).recipe.network.ports.contains(7173L))
  }
}
