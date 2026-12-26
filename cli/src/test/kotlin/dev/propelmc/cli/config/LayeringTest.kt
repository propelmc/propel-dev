package dev.propelmc.cli.config

import dev.propelmc.cli.gradle.ProjectMetadata
import dev.propelmc.cli.testing.pluginJar
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** What [RecipeSynthesizer.layers] makes of a recipe, and why it refuses others. */
class LayeringTest {

  /** Brings the plugins that were put in it, and downloads for those that say so. */
  private class Jars(private val plugins: Map<PluginSource, PluginDescriptor>) : LocalJars {
    override fun inDirectory(path: String): List<String>? = null

    override fun pluginName(path: String) = plugins[PluginSource.Path(path)]?.name

    override fun pluginsOf(source: PluginSource) =
        plugins[source]?.let {
          val path = (source as? PluginSource.Path)?.path
          val fileName = path?.substringAfterLast('/') ?: "${it.name}.jar"
          listOf(pluginJar(it, fileName, source))
        }

    override fun downloads(plugin: PluginJar) = plugin.descriptor.downloads
  }

  private val metadata =
      ProjectMetadata(
          jarPath = "build/libs/shop.jar",
          paperVersion = "26.3",
          mainClass = "com.acme.shop.Shop",
          pluginName = "Shop",
          version = "1.0.0",
          depend = listOf("Carts"),
      )
  private val dynamic = ModeSelection(ReloadMode.DYNAMIC, null, instant = true)
  private val paper = ServerSpec("paper", ServerSource.Managed("26.3"), eula = true)

  private val lib = PluginSource.Modrinth("lib", "2.0")
  private val carts = PluginSource.Path("libs/Carts.jar")
  private val chat = PluginSource.Path("libs/Chat.jar")

  /** As BKCommonLib is: for Paper, but for Bukkit's servers as well. */
  private val ofLib = PluginDescriptor("Lib", startsEarly = true)
  private val forBoth =
      ofLib.copy(
          isPaperPlugin = true,
          isMojangMapped = true,
          forBukkit = ofLib,
      )
  private val ofCarts = PluginDescriptor("Carts")
  private val installed =
      mapOf(lib to forBoth, carts to ofCarts, chat to PluginDescriptor("Chat", listOf("Talk")))
  private val recipe =
      PropelToml(paper, name = "shop", plugins = listOf(carts, chat, lib), world = "seed")

  private fun layering(
      recipe: PropelToml = this.recipe,
      plugins: Map<PluginSource, PluginDescriptor> = installed,
      metadata: ProjectMetadata = this.metadata,
      selection: ModeSelection = dynamic,
      tuning: SnapshotTuning = SnapshotTuning(),
  ) = RecipeSynthesizer(Jars(plugins), tuning).layers(recipe, metadata, selection)

  private fun layers(
      recipe: PropelToml = this.recipe,
      plugins: Map<PluginSource, PluginDescriptor> = installed,
      metadata: ProjectMetadata = this.metadata,
  ): Layering.Layers {
    val layering = layering(recipe, plugins, metadata)
    return layering as? Layering.Layers ?: error((layering as Layering.Refused).reason.orEmpty())
  }

  private fun assertRefused(
      reason: String,
      recipe: PropelToml = this.recipe,
      plugins: Map<PluginSource, PluginDescriptor> = installed,
  ) = assertEquals(reason, (layering(recipe, plugins) as Layering.Refused).reason)

  @Test
  fun `layer 0 is the same for whoever does not know the project's plugin`() {
    val own = PluginSource.Path("libs/Shop.jar")
    val withOwn = recipe.copy(plugins = recipe.plugins + own, files = listOf(inLib, beside))
    val plugins = installed + (own to PluginDescriptor("Shop"))
    val known = layers(withOwn, plugins).server
    val unknown = RecipeSynthesizer(Jars(emptyMap()), SnapshotTuning()).layerZero(withOwn)
    assertEquals(PropelTomlWriter.write(known), PropelTomlWriter.write(unknown))
    assertNull(LayerPlanner.problemOf(withOwn))
  }

  private val inLib = FileCopy("dev/lib.yml", "plugins/Lib/config.yml")
  private val beside = FileCopy("dev/ops.json", "ops.json")

  private fun List<PluginJar>.names() = map { it.descriptor.name }

  // ── The bottom layer ────────────────────────────────────────────────

  @Test
  fun `the server knows nothing of the project`() {
    val server = layers().server

    assertNull(server.name)
    assertNull(server.world)
    assertEquals(listOf(PluginSource.Path(RecipeSynthesizer.COMPANION_JAR)), server.plugins)
    assertEquals(listOf(RecipeSynthesizer.AGENT_DEST), server.files.map { it.dest })
    assertEquals(
        listOf("-javaagent:/srv/server/.propel-dev/propel-dev-agent.jar=-"),
        server.java.args,
        "the agent hears later what to record",
    )
    assertEquals(VmSpec(memoryMib = 1536), server.vm)
    assertEquals(
        SnapshotSpec(settle = HumanDuration(0), prep = false, bake = false),
        server.snapshot,
        "and the first player's wait is left to Propel, so it is paid here, once",
    )
  }

  @Test
  fun `two projects with the same server have the same one, to the letter`() {
    val properties = listOf("motd" to "Shop", "max-players" to 5, "level-name" to "market")
    fun withServer(recipe: PropelToml, properties: Map<String, Any>) =
        recipe.copy(server = paper.copy(properties = properties))
    val one = withServer(recipe, properties.toMap())
    val other =
        withServer(
            PropelToml(paper, files = listOf(FileCopy("a", "plugins/Else/a.yml"))),
            (properties.dropLast(1).reversed() + ("level-name" to "arena")).toMap(),
        )
    val another = metadata.copy(pluginName = "Else", mainClass = "a.Else", depend = emptyList())

    assertEquals(
        PropelTomlWriter.write(layers(one).server),
        PropelTomlWriter.write(layers(other, metadata = another).server),
    )
    assertEquals("market", layers(one).devWorld.name)
    assertEquals("arena", layers(other).devWorld.name)
  }

  @Test
  fun `what the recipe says about the server itself is the server's`() {
    val files =
        listOf(FileCopy("b", "config/b.yml"), FileCopy("a", "bukkit.yml"), FileCopy("c", "c/d"))
    val server =
        layers(
                recipe.copy(
                    files = files,
                    vm = VmSpec(memoryMib = 2048),
                    java = JavaSpec(args = listOf("-Da=b")),
                    network = NetworkSpec(ports = listOf(8123)),
                    snapshot = SnapshotSpec(warmupJoin = false, settle = HumanDuration(0)),
                )
            )
            .server

    assertEquals(
        listOf(
            "bukkit.yml",
            "c/d",
            "config/b.yml",
            RecipeSynthesizer.AGENT_DEST,
        ),
        server.files.map { it.dest },
        "in one order, whatever the recipe's",
    )
    assertEquals(2048, server.vm.memoryMib)
    assertEquals("-Da=b", server.java.args.first())
    assertEquals(listOf(8123L, 7173L), server.network.ports)
    assertEquals(false, server.snapshot.warmupJoin)
  }

  @Test
  fun `and it is held to Propel's rules`() {
    val tight = recipe.copy(network = NetworkSpec(ports = (1L..64L).toList()))
    assertTrue(
        runCatching { layering(tight) }.exceptionOrNull() is PropelTomlException,
        "there is no room for the companion's port",
    )
  }

  // ── Who goes where ──────────────────────────────────────────────────

  @Test
  fun `who waits comes with the project's plugin, and the others before`() {
    val layers = layers()
    assertEquals(listOf("Carts"), layers.waiting.map { it.jar }.names())
    assertEquals(listOf("Chat", "Lib"), layers.staying.names())
    assertFalse(layers.staying.any { it.descriptor.isPaperPlugin }, "to a running server")
  }

  @Test
  fun `those that stay load after what they build on, as Bukkit sees them`() {
    val api = PluginSource.Path("libs/Zapi.jar")
    // Paper would have loaded them the other way around.
    val forPaper = ofLib.copy(loadbefore = listOf("Zapi"), isPaperPlugin = true)
    val plugins =
        installed +
            (api to PluginDescriptor("Zapi")) +
            (lib to
                forPaper.copy(
                    isMojangMapped = true,
                    forBukkit = PluginDescriptor("Lib", depend = listOf("Zapi")),
                ))
    val layers = layers(recipe.copy(plugins = recipe.plugins + api), plugins)
    assertEquals(listOf("Chat", "Zapi", "Lib"), layers.staying.names())
  }

  @Test
  fun `each file goes with whom it is for`() {
    val mine =
        listOf(
            FileCopy("lines.yml", "plugins/Shop/lines.yml"),
            FileCopy("carts.yml", "./plugins//Carts/config.yml"),
        )
    val others =
        listOf(
            FileCopy("lib.yml", "plugins/Lib/config.yml"),
            FileCopy("stats.yml", "plugins/bStats/config.yml"),
            FileCopy("shared.yml", "plugins/shared.yml"),
            FileCopy("shops.yml", "plugins/Shops/config.yml"),
        )
    val layers = layers(recipe.copy(files = mine + others + FileCopy("b", "bukkit.yml")))

    assertEquals(others, layers.files)
    assertEquals(mine, layers.lateFiles)
    assertEquals(
        listOf("bukkit.yml", RecipeSynthesizer.AGENT_DEST),
        layers.server.files.map { it.dest },
    )
  }

  @Test
  fun `the project's own plugin is nowhere`() {
    val own = PluginSource.Path(metadata.jarPath)
    val published = PluginSource.Modrinth("shop", "0.9")
    val layers =
        layers(
            recipe.copy(plugins = recipe.plugins + own + published),
            installed + (published to PluginDescriptor("Shop")),
        )
    assertEquals(
        setOf("Carts", "Chat", "Lib"),
        (layers.staying + layers.waiting.map { it.jar }).names().toSet(),
    )
  }

  // ── Who needs a server of their own ─────────────────────────────────

  @Test
  fun `natively everything is in the snapshot, and nobody asks why`() {
    val native = ModeSelection(ReloadMode.NATIVE, "reason", instant = true)
    assertNull((layering(selection = native) as Layering.Refused).reason)
  }

  @Test
  fun `the project's own server jar starts with everything`() {
    val own = paper.copy(source = ServerSource.Jar("paper.jar"))
    // By its version, nobody could tell whether it translates either.
    val mapped = installed.mapValues { it.value.copy(isMojangMapped = true) }
    assertRefused("the server's jar is the project's own", recipe.copy(server = own), mapped)
  }

  @Test
  fun `so does a server whose start the recipe describes`() {
    for (snapshot in
        listOf(
            SnapshotSpec(warmup = listOf(Warmup("lp sync"))),
            SnapshotSpec(ready = "log:Done"),
            SnapshotSpec(settle = HumanDuration(1)),
            SnapshotSpec(prep = true),
        )) {
      assertRefused(
          "[snapshot] in propel.toml says how the server starts",
          recipe.copy(snapshot = snapshot),
      )
    }
    assertRefused(
        "propel.toml asks for a first start (snapshot.bake)",
        recipe.copy(snapshot = SnapshotSpec(bake = true)),
    )
    assertRefused(
        "propel.toml wants no layers (snapshot.layers)",
        recipe.copy(snapshot = SnapshotSpec(layers = false)),
    )
    val harmless =
        SnapshotSpec(settle = HumanDuration(0), prep = false, warmupJoin = true, layers = true)
    val server = layers(recipe.copy(snapshot = harmless)).server
    assertEquals(true, server.snapshot.warmupJoin)
    assertNull(server.snapshot.layers, "a Propel from before that key takes this one as well")
  }

  @Test
  fun `and one that takes files as it starts`() {
    assertRefused(
        "only a starting server takes what is in plugins/update/",
        recipe.copy(files = listOf(FileCopy("a.jar", "plugins/update/Lib.jar"))),
    )
    assertRefused(
        "propel.toml copies a plugin's jar into plugins/",
        recipe.copy(files = listOf(FileCopy("a.jar", "plugins/More.jar"))),
    )
  }

  @Test
  fun `and one whose JVM needs a file of the plugins'`() {
    assertRefused(
        "[java] args name a file in plugins/, which is not there yet as the server starts",
        recipe.copy(java = JavaSpec(args = listOf("-javaagent:plugins/Spy/agent.jar"))),
    )
  }

  @Test
  fun `and one that reads a file about its plugins once they are there`() {
    for (file in listOf("permissions.yml", "help.yml")) {
      val files = listOf(FileCopy("dev/$file", "./$file"))
      assertRefused(
          "the server reads $file only once, after it has its plugins",
          recipe.copy(files = files),
      )
      // Whoever waits comes after that in any server.
      layers(recipe.copy(files = files, plugins = listOf(carts)))
    }
    // The companion has the server read its aliases again.
    layers(recipe.copy(files = listOf(FileCopy("a", "commands.yml"))))
  }

  @Test
  fun `a jar whose name is no path on the server goes there another way`() {
    for (source in listOf(carts, chat)) {
      val odd = PluginSource.Path(source.path.replace("libs/", "libs/a:"))
      val plugins = installed + (odd to installed.getValue(source))
      assertRefused(
          "the name of ${odd.path.substringAfter('/')} does not work on every system",
          recipe.copy(plugins = recipe.plugins - source + odd),
          plugins,
      )
    }
  }

  @Test
  fun `a plugin that only a starting server loads is named`() {
    assertRefused(
        "only a starting server can load Lib.jar",
        plugins = installed + (lib to forBoth.copy(forBukkit = null)),
    )
    assertRefused(
        "it takes a server to tell which plugins there are",
        plugins = installed - lib,
    )
  }

  @Test
  fun `so is one that Paper translates`() {
    val older = recipe.copy(server = paper.copy(source = ServerSource.Managed("1.21.11")))
    val mapped = installed.mapValues { it.value.copy(isMojangMapped = true) }
    assertEquals(listOf("Carts"), layers(older, mapped).waiting.map { it.jar }.names())

    assertRefused(
        "Paper first has to translate Carts.jar, again after each change of it\n" +
            "If that plugin uses no server internals by Spigot's names, spare it that: put " +
            "'paperweight-mappings-namespace: mojang' into the manifest of its jar",
        older,
        mapped + (carts to ofCarts),
    )
    // Nobody here builds that one, or could change it.
    val published = PluginSource.Modrinth("carts", "1.0")
    assertRefused(
        "Paper first has to translate Carts.jar",
        older.copy(plugins = listOf(published, chat, lib)),
        mapped + (published to ofCarts),
    )
    // Loaded as it is, and translated before the snapshot.
    val stays = mapped + (chat to PluginDescriptor("Chat"))
    assertEquals(listOf("Chat", "Lib"), layers(older, stays).staying.names())
  }

  // ── Plugins that download ───────────────────────────────────────────

  private val perms = PluginSource.Modrinth("luckperms", "5.5")
  private val economy = PluginSource.Modrinth("economy", "1.0")
  private val downloading = installed + (perms to PluginDescriptor("Perms", downloads = true))
  private val withPerms = recipe.copy(plugins = recipe.plugins + perms)

  private fun companionAnd(vararg jars: String) =
      (jars.map { ".propel/session/waiting/$it" } + RecipeSynthesizer.COMPANION_JAR).map(
          PluginSource::Path
      )

  @Test
  fun `one that downloads does so at a first start of layer 0, and is loaded like the others`() {
    val inPerms = FileCopy("dev/perms.yml", "plugins/Perms/config.yml")
    val layers = layers(withPerms.copy(files = listOf(inLib, inPerms, beside)), downloading)

    assertEquals(companionAnd("Perms.jar"), layers.server.plugins)
    assertEquals(true, layers.server.snapshot.bake)
    assertEquals(
        listOf("ops.json", "plugins/Perms/config.yml", ".propel-dev/waiting/downloading.json"),
        layers.server.files.map { it.dest }.dropLast(1),
        "its files may say what it needs",
    )
    assertEquals(listOf("Perms"), layers.downloading.names())
    assertEquals(listOf("Chat", "Lib", "Perms"), layers.staying.names())
    assertEquals(listOf("Carts"), layers.waiting.map { it.jar.descriptor.name })
    assertEquals(listOf(inLib, inPerms), layers.files)
  }

  @Test
  fun `so does one that waits, with whoever it does not start without`() {
    val needs = PluginDescriptor("Perms", depend = listOf("Economy"), downloads = true)
    val plugins = downloading + (perms to needs) + (economy to PluginDescriptor("Economy"))
    val onPerms = metadata.copy(depend = listOf("Perms"))
    val layers = layers(withPerms.copy(plugins = listOf(perms, chat, economy)), plugins, onPerms)

    assertEquals(companionAnd("Economy.jar", "Perms.jar"), layers.server.plugins)
    assertEquals(listOf("Economy", "Perms"), layers.waiting.map { it.jar.descriptor.name })
    assertEquals(listOf("Chat"), layers.staying.names())
  }

  @Test
  fun `projects share it wherever they have the jars, and whichever of them waits`() {
    fun server(waits: String, vararg jars: String): PropelToml {
      val plugins: Map<PluginSource, PluginDescriptor> = jars.associate { path ->
        val name = path.removeSuffix(".jar").substringAfter('/')
        PluginSource.Path(path) to PluginDescriptor(name, downloads = true)
      }
      val named = recipe.copy(plugins = plugins.keys.toList())
      val layers = layers(named, plugins, metadata.copy(depend = listOf(waits)))
      assertEquals(listOf(waits), layers.waiting.map { it.jar.descriptor.name })
      return layers.server
    }
    val one = server("Economy", "libs/Perms.jar", "libs/Economy.jar")
    assertEquals(companionAnd("Economy.jar", "Perms.jar"), one.plugins)
    assertEquals(one, server("Perms", "economy/Economy.jar", "perms/Perms.jar"))
  }

  @Test
  fun `where nobody has to download, layer 0 is the bare one`() {
    for (recipe in
        listOf(
            withPerms.copy(network = NetworkSpec(egress = "nat")),
            withPerms.copy(snapshot = SnapshotSpec(bake = false)),
        )) {
      val layers = layers(recipe, downloading)
      assertEquals(companionAnd(), layers.server.plugins)
      assertEquals(false, layers.server.snapshot.bake)
      assertEquals(emptyList<String>(), layers.downloading.names())
    }
  }

  @Test
  fun `one that does not start without what changes here needs a server of the project's own`() {
    val only =
        "Perms.jar may download what it needs as it first starts, " +
            "again after each change of a plugin\n" +
            "With egress = \"nat\" under [network] in propel.toml every server has a network, " +
            "and such a change takes seconds"
    for (needed in listOf("Shop", "Chat")) {
      val needs = PluginDescriptor("Perms", depend = listOf(needed), downloads = true)
      assertRefused(only, withPerms, downloading + (perms to needs))
    }
    // Whoever builds none of the plugins has little to change.
    assertRefused(
        "Perms.jar may download what it needs as it first starts",
        recipe.copy(plugins = listOf(perms)),
        mapOf(perms to PluginDescriptor("Perms", depend = listOf("Shop"), downloads = true)),
    )
  }
}
