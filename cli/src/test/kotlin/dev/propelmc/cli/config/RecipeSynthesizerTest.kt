package dev.propelmc.cli.config

import dev.propelmc.cli.gradle.ProjectMetadata
import dev.propelmc.cli.testing.pluginJar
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
      val plugins: Map<PluginSource, List<PluginJar>> = emptyMap(),
  ) : LocalJars {
    override fun inDirectory(path: String) = directories[path]

    override fun pluginName(path: String) = names[path]

    override fun pluginsOf(source: PluginSource) = plugins[source]

    override fun downloads(plugin: PluginJar) = plugin.descriptor.downloads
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

  private val tuning = SnapshotTuning(vcpus = 6)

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
      tuning: SnapshotTuning = this.tuning,
  ) = RecipeSynthesizer(jars, tuning).synthesize(recipe, metadata, selection)

  // ── The whole recipe ────────────────────────────────────────────────

  @Test
  fun `a dynamic session adds what it needs and keeps the rest`() {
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
                    waits +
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
            snapshot = full.snapshot.copy(prep = false, bake = true),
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
        listOf(Warmup("shop seed", expect = null)),
        synthesized.snapshot.warmup,
    )

    // Nor can it wait for one that the project's builds on. Nobody can tell of this jar.
    assertNull(synthesize(ciRecipe.copy(plugins = listOf(luckperms))).recipe.snapshot.ready)

    // Where everybody is there that the recipe names, all of it stays.
    val kept = synthesize(ciRecipe.copy(plugins = emptyList())).recipe
    assertEquals("log:Shop enabled", kept.snapshot.ready)
    assertEquals("seeded", kept.snapshot.warmup.first().expect)

    // One more may come as a file.
    val jar = FileCopy("libs/Extra.jar", "plugins/Extra.jar")
    val withFile = ciRecipe.copy(plugins = emptyList(), files = listOf(jar))
    assertNull(synthesize(withFile).recipe.snapshot.ready)
  }

  // ── What the recipe leaves open ─────────────────────────────────────

  @Test
  fun `a snapshot is made for a server that is built often, unless the recipe says otherwise`() {
    val lean = synthesize().recipe
    assertEquals(VmSpec(memoryMib = 1536, vcpus = 6), lean.vm)
    assertEquals(SnapshotSpec(settle = HumanDuration(0), prep = false, bake = false), lean.snapshot)
    assertNull(lean.snapshot.warmupJoin, "Propel's default spares the first player the wait")

    val said =
        PropelToml(
            paper,
            vm = VmSpec(memoryMib = 2048, vcpus = 1),
            snapshot = SnapshotSpec(settle = HumanDuration(5), prep = true, warmupJoin = false),
        )
    val kept = synthesize(said).recipe
    assertEquals(said.vm, kept.vm)
    assertEquals(said.snapshot.copy(bake = false), kept.snapshot)
  }

  @Test
  fun `a heap was chosen for the memory that Propel gives a server`() {
    val vm = synthesize(PropelToml(paper, java = JavaSpec(heap = "1536M"))).recipe.vm
    assertEquals(VmSpec(vcpus = 6), vm)
  }

  @Test
  fun `the memory that the environment asks for is held to Propel's rules`() {
    assertEquals(3072, synthesize(tuning = tuning.copy(memoryMib = 3072)).recipe.vm.memoryMib)
    for (size in listOf(0L, 1001L, 100L)) {
      val e =
          assertThrows(PropelTomlException::class.java) {
            synthesize(tuning = tuning.copy(memoryMib = size))
          }
      assertEquals("The environment has a problem", e.headline)
      assertTrue(e.problems.single().startsWith("PROPEL_DEV_MEMORY_MIB: must be even"), e.message)
    }
    val vm = VmSpec(memoryMib = 2048)
    val said = synthesize(PropelToml(paper, vm = vm), tuning = tuning.copy(memoryMib = 1))
    assertEquals(2048, said.recipe.vm.memoryMib, "the recipe goes first")
  }

  @Test
  fun `natively everything is left to Propel`() {
    val recipe = synthesize(selection = native, tuning = tuning.copy(memoryMib = 1)).recipe
    assertEquals(VmSpec(), recipe.vm)
    assertEquals(SnapshotSpec(), recipe.snapshot)
  }

  @Test
  fun `a world is loaded before the snapshot on request`() {
    val warmup =
        Warmup("propeldev warmup-world", "World warmup (done|failed)", HumanDuration(30_000))
    val recipe = synthesize(full, tuning = tuning.copy(warmupWorld = true)).recipe
    assertEquals(full.snapshot.warmup + warmup, recipe.snapshot.warmup)
  }

  // ── The plugins it builds on ────────────────────────────────────────

  /** Tells the companion to find out who waits. */
  private val waits = FileCopy(".propel/session/waiting/project.json", "$WAITING/project.json")
  private val list = FileCopy(".propel/session/waiting/plugins.json", "$WAITING/plugins.json")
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

    assertTrue(waits in synthesized.files, synthesized.files.toString())
    assertTrue(luckperms in synthesized.plugins, "they are in the bake")
    assertEquals(true, synthesized.snapshot.bake, "which there has to be, also with a network")
    assertNull(synthesized.snapshot.ready)
    assertEquals(Warmup("lp sync", expect = null), synthesized.snapshot.warmup.first())
  }

  @Test
  fun `one that builds on none may have others build on it`() {
    val synthesized = synthesize(full).recipe
    assertTrue(waits in synthesized.files, "what LuckPerms needs, nobody knows")
    assertEquals(true, synthesized.snapshot.bake)
    assertEquals("lp sync", synthesized.snapshot.warmup.first().line)
  }

  @Test
  fun `natively they all start with the server`() {
    val natively = synthesize(full, native, metadata = withDependency).recipe
    assertTrue(natively.files.none { WAITING in it.dest }, natively.files.toString())
    assertEquals(full.snapshot, natively.snapshot)
  }

  // ── One start ───────────────────────────────────────────────────────

  private val vault = PluginSource.Path("libs/Vault.jar")
  private val other = PluginSource.Path("libs/Else.jar")

  private fun known(vararg plugins: Pair<PluginSource, PluginDescriptor>) =
      FakeJars(
          plugins = plugins.associate { (from, it) -> from to listOf(pluginJar(it, source = from)) }
      )

  private val mapped = PluginDescriptor("LuckPerms", isMojangMapped = true)
  private val both =
      known(
          luckperms to mapped,
          other to PluginDescriptor("Else"),
          vault to PluginDescriptor("Vault"),
      )
  private val withPlugins = PropelToml(paper, plugins = listOf(luckperms, other))

  private fun assertStartsTwice(
      recipe: PropelToml = withPlugins,
      jars: LocalJars = both,
      why: String,
  ) {
    val synthesized = synthesize(recipe, jars = jars, metadata = withDependency)
    assertTrue(waits in synthesized.recipe.files, why)
    assertEquals(true, synthesized.recipe.snapshot.bake, why)
    assertEquals(recipe.plugins + companion, synthesized.recipe.plugins, why)
    assertNull(synthesized.waiting, why)
    assertFalse(list in synthesized.recipe.files, why)
  }

  @Test
  fun `where the jars tell who waits, the server starts once, with them in their place`() {
    val recipe =
        withPlugins.copy(
            plugins = listOf(luckperms, other, vault),
            snapshot = SnapshotSpec(ready = "log:LuckPerms enabled"),
        )
    val synthesized =
        synthesize(
            recipe,
            jars = both,
            metadata = metadata.copy(softdepend = listOf("Vault", "LuckPerms")),
        )

    assertEquals(listOf(other, companion), synthesized.recipe.plugins)
    assertEquals(false, synthesized.recipe.snapshot.bake)
    assertFalse(waits in synthesized.recipe.files)
    assertNull(synthesized.recipe.snapshot.ready, "nobody says that yet")
    assertEquals(listOf("LuckPerms", "Vault"), synthesized.waiting?.map { it.jar.descriptor.name })
    assertEquals(
        listOf(
            FileCopy(".propel/session/waiting/LuckPerms.jar", "$WAITING/LuckPerms.jar"),
            FileCopy("libs/Vault.jar", "$WAITING/Vault.jar"),
            list,
        ),
        synthesized.recipe.files.dropLast(1),
    )
    assertEquals(
        synthesized.recipe,
        PropelTomlReader.read(PropelTomlWriter.write(synthesized.recipe)),
    )
  }

  @Test
  fun `a directory gives way to those of its jars that start with the server`() {
    val libs = PluginSource.Path("libs")
    val jars =
        FakeJars(
            plugins =
                mapOf(
                    libs to
                        listOf(
                            pluginJar(PluginDescriptor("Else")),
                            pluginJar(PluginDescriptor("LuckPerms")),
                        )
                )
        )
    val recipe = PropelToml(paper, plugins = listOf(libs))
    assertEquals(
        listOf(PluginSource.Path("libs/Else.jar"), companion),
        synthesize(recipe, jars = jars, metadata = withDependency).recipe.plugins,
    )
    assertEquals(listOf(libs, companion), synthesize(recipe, jars = jars).recipe.plugins)
  }

  @Test
  fun `the companion hears that nobody waits, as it would keep everyone's data otherwise`() {
    val stays = known(luckperms to PluginDescriptor("LuckPerms", isPaperPlugin = true))
    val recipe =
        PropelToml(
            paper,
            plugins = listOf(luckperms),
            snapshot = SnapshotSpec(ready = "log:LuckPerms enabled"),
        )
    val synthesized = synthesize(recipe, jars = stays, metadata = withDependency)

    assertEquals(listOf(luckperms, companion), synthesized.recipe.plugins)
    assertEquals(false, synthesized.recipe.snapshot.bake)
    assertEquals(emptyList<WaitingJar>(), synthesized.waiting)
    assertEquals(list, synthesized.recipe.files.first())
    assertEquals("log:LuckPerms enabled", synthesized.recipe.snapshot.ready, "it runs there")
    assertEquals(synthesized.recipe, synthesize(recipe, jars = stays).recipe, "on none as well")
  }

  @Test
  fun `a server whose jars do not tell enough starts twice`() {
    assertStartsTwice(jars = known(luckperms to mapped), why = "one that cannot be read")
    val twins = known(luckperms to mapped, other to PluginDescriptor("luckperms"))
    assertStartsTwice(jars = twins, why = "two of one name")
    for (dest in listOf("plugins/More.jar", "./plugins//more.JAR")) {
      val recipe = withPlugins.copy(files = listOf(FileCopy("More.jar", dest)))
      val synthesized = synthesize(recipe, jars = both, metadata = withDependency).recipe
      assertEquals(true, synthesized.snapshot.bake, dest)
    }
    val seeded =
        paper.copy(
            source = ServerSource.Jar("paper.jar"),
            seedFiles = listOf(SeedFile("plugins/More.jar", "https://a.org/M.jar", "0".repeat(64))),
        )
    val known = known(luckperms to mapped)
    assertStartsTwice(
        PropelToml(seeded, plugins = listOf(luckperms)),
        known,
        "a plugin among the seed files",
    )
    val asked = withPlugins.copy(snapshot = SnapshotSpec(bake = true))
    assertStartsTwice(asked, why = "the recipe asks for it")
  }

  @Test
  fun `and so does one with a plugin that downloads, as only Propel's bake has a network`() {
    val downloads = PluginDescriptor("LuckPerms", downloads = true)
    val waits = known(luckperms to downloads, other to PluginDescriptor("Else"))
    assertStartsTwice(jars = waits, why = "one that waits")
    val stays = known(luckperms to mapped, other to PluginDescriptor("Else", downloads = true))
    assertStartsTwice(jars = stays, why = "one that does not")

    fun bakes(recipe: PropelToml, metadata: ProjectMetadata = withDependency) =
        synthesize(recipe, jars = waits, metadata = metadata).recipe.snapshot.bake
    assertEquals(false, bakes(withPlugins.copy(network = NetworkSpec(egress = "nat"))))
    val told = withPlugins.copy(snapshot = SnapshotSpec(bake = false))
    assertEquals(false, bakes(told), "the recipe says that nobody downloads")
    assertEquals(true, bakes(withPlugins, metadata), "also where nobody waits")
  }

  @Test
  fun `nobody goes through the jars where it makes no difference who downloads`() {
    val jars =
        object : LocalJars by both {
          override fun downloads(plugin: PluginJar) = error("it takes a while")
        }
    for (recipe in
        listOf(
            withPlugins.copy(network = NetworkSpec(egress = "nat")),
            withPlugins.copy(snapshot = SnapshotSpec(bake = false)),
            withPlugins.copy(
                server = paper.copy(source = ServerSource.Managed("1.21.11")),
                plugins = listOf(vault),
            ),
        )) {
      synthesize(recipe, jars = jars, metadata = metadata.copy(softdepend = listOf("Vault")))
    }
  }

  @Test
  fun `and one that would have to translate a waiting plugin for each restored server`() {
    val unmapped = known(luckperms to mapped, vault to PluginDescriptor("Vault"))
    val onVault = metadata.copy(depend = listOf("Vault"))
    fun startsOnce(server: ServerSpec, metadata: ProjectMetadata): Boolean {
      val recipe = PropelToml(server, plugins = listOf(luckperms, vault))
      return synthesize(recipe, jars = unmapped, metadata = metadata).recipe.snapshot.bake == false
    }
    val versions =
        mapOf(
            "1.20.4" to true,
            "1.20.5" to false,
            "1.21" to false,
            "1.21.11" to false,
            "26.1" to true,
            "26.3" to true,
            "1.21-rc1" to false,
        )
    for ((version, once) in versions) {
      val server = paper.copy(source = ServerSource.Managed(version))
      assertEquals(once, startsOnce(server, onVault), version)
      assertTrue(startsOnce(server, withDependency), "$version, with Mojang's names")
    }
    val own = paper.copy(source = ServerSource.Jar("paper.jar"))
    assertFalse(startsOnce(own, onVault), "whose version nobody knows")
  }

  @Test
  fun `the project's own plugin is taken out, also where it comes from elsewhere`() {
    val published = PluginSource.Modrinth("shop", "0.9")
    val recipe =
        PropelToml(
            paper,
            plugins = listOf(published, other),
            snapshot = SnapshotSpec(ready = "log:Shop enabled"),
        )
    val jars = known(published to PluginDescriptor("Shop"), other to PluginDescriptor("Else"))
    val synthesized = synthesize(recipe, jars = jars).recipe
    assertEquals(listOf(other, companion), synthesized.plugins)
    assertNull(synthesized.snapshot.ready)
    val own = PluginSource.Path(metadata.jarPath)
    assertEquals(listOf(other, own, companion), synthesize(recipe, native, jars).recipe.plugins)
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
    assertTrue(error.problems.single().contains("at most 18 extra ports"), error.message)

    val taken = PropelToml(paper, files = listOf(FileCopy("a", ".propel-dev/propel-dev-agent.jar")))
    val duplicate = assertThrows(PropelTomlException::class.java) { synthesize(taken) }
    assertTrue(duplicate.problems.single().contains("duplicate"), duplicate.message)
    assertFalse(synthesize(fullHouse, bare).recipe.network.ports.contains(7173L))
  }

  private companion object {
    const val WAITING = ".propel-dev/waiting"
  }
}
