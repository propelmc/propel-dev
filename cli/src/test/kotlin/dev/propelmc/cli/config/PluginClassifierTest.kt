package dev.propelmc.cli.config

import dev.propelmc.cli.testing.pluginJar
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

/**
 * [PluginClassifier] has to come to the result of the companion's `Dependencies`, so the cases are
 * the ones of its tests.
 */
class PluginClassifierTest {

  private fun plugin(
      name: String,
      depend: List<String> = emptyList(),
      softdepend: List<String> = emptyList(),
      loadbefore: List<String> = emptyList(),
      provides: List<String> = emptyList(),
      startsEarly: Boolean = false,
      isPaperPlugin: Boolean = false,
  ) =
      PluginDescriptor(
          name,
          provides,
          depend,
          softdepend,
          loadbefore,
          startsEarly = startsEarly,
          isPaperPlugin = isPaperPlugin,
      )

  /** A Paper plugin with a `plugin.yml` that comes to the same. */
  private fun PluginDescriptor.forBoth() = copy(isPaperPlugin = true, forBukkit = this)

  private fun split(
      vararg plugins: PluginDescriptor,
      project: PluginDescriptor,
  ): PluginSplit =
      PluginClassifier.split(plugins.map { pluginJar(it) }, project) ?: error("the jars tell")

  /** A project whose plugin has these as its `softdepend`. */
  private fun on(vararg names: String) = plugin("Shop", softdepend = names.toList())

  /** Who stays, and who waits for which moment. Each list is in the order to load them in. */
  private fun assertSplit(
      split: PluginSplit,
      staying: List<String> = emptyList(),
      beforeWorld: List<String> = emptyList(),
      beforePlugin: List<String> = emptyList(),
      afterPlugin: List<String> = emptyList(),
      message: String? = null,
  ) {
    fun at(start: LateStart) =
        split.waiting.filter { it.start == start }.map { it.jar.descriptor.name }
    assertEquals(staying, split.staying.map { it.descriptor.name }, message)
    assertEquals(beforeWorld, at(LateStart.BEFORE_WORLD), message)
    assertEquals(beforePlugin, at(LateStart.BEFORE_PLUGIN), message)
    assertEquals(afterPlugin, at(LateStart.AFTER_PLUGIN), message)
  }

  // ── What the project's plugin builds on ─────────────────────────────

  @Test
  fun `everything that what it builds on builds on waits too, each before whoever needs it`() {
    val split =
        split(
            plugin("Economy", depend = listOf("Vault")),
            plugin("Else"),
            plugin("Vault", softdepend = listOf("Core", "Missing")),
            plugin("Core"),
            project = on("Economy"),
        )
    assertSplit(split, listOf("Else"), beforePlugin = listOf("Core", "Vault", "Economy"))
  }

  @Test
  fun `so does whoever else builds on one of them`() {
    val split =
        split(
            plugin("ShopsAddon", depend = listOf("Shops")),
            plugin("Shops", depend = listOf("Vault")),
            plugin("Vault"),
            project = on("Vault"),
        )
    assertSplit(split, beforePlugin = listOf("Vault", "Shops", "ShopsAddon"))
  }

  @Test
  fun `and one that says it loads before them`() {
    val vault = plugin("Vault")
    val setup = plugin("Setup", loadbefore = listOf("Vault"))
    assertSplit(split(vault, setup, project = on("Vault")), beforePlugin = listOf("Setup", "Vault"))
    assertSplit(
        split(vault, setup.copy(loadbefore = listOf("vault")), project = on("Vault")),
        staying = listOf("Setup"),
        beforePlugin = listOf("Vault"),
        message = "where Paper minds the case",
    )
  }

  @Test
  fun `one that loads before the project's plugin is one of them`() {
    assertSplit(
        split(plugin("Setup", loadbefore = listOf("Shop")), project = on()),
        beforePlugin = listOf("Setup"),
    )
  }

  @Test
  fun `a plugin is known by what it provides, in any case`() {
    val split =
        split(
            plugin("Economy", depend = listOf("vault")),
            plugin("NewVault", provides = listOf("Vault")),
            project = on("ECONOMY"),
        )
    assertSplit(split, beforePlugin = listOf("NewVault", "Economy"))
  }

  @Test
  fun `a plugin that nobody installed is nobody who could wait`() {
    assertSplit(
        split(plugin("Vault", softdepend = listOf("Missing")), project = on("LuckPerms")),
        staying = listOf("Vault"),
    )
  }

  // ── Whose data somebody wants kept ──────────────────────────────────

  @Test
  fun `whose data is to be kept too waits as if the project's plugin built on it`() {
    val plugins =
        arrayOf(
            plugin("Else"),
            plugin("Extra", depend = listOf("LuckPerms")),
            plugin("LuckPerms", softdepend = listOf("Core")),
            plugin("Core"),
            plugin("Vault"),
        )
    val split = split(*plugins, project = on("Vault").copy(keepData = listOf("luckperms", "Gone")))
    val waiting = listOf("Core", "LuckPerms", "Extra", "Vault")
    assertSplit(split, listOf("Else"), beforePlugin = waiting)
    assertSplit(
        split(*plugins, project = on("Vault", "LuckPerms")),
        listOf("Else"),
        beforePlugin = waiting,
    )
    assertEquals(
        listOf(
            "LuckPerms builds on it",
            "keep_data in propel.toml",
            "builds on LuckPerms",
            "Shop builds on it",
        ),
        split.waiting.map { it.reason },
    )
  }

  @Test
  fun `to ask for one that waits anyway changes nothing`() {
    val plugins =
        arrayOf(
            plugin("Signs", softdepend = listOf("Shop", "Core")),
            plugin("Core"),
            plugin("Vault"),
        )
    val split =
        split(*plugins, project = on("Vault").copy(keepData = listOf("Signs", "Vault", "Shop")))
    assertSplit(
        split,
        listOf("Core"),
        beforePlugin = listOf("Vault"),
        afterPlugin = listOf("Signs"),
    )
    assertEquals(listOf("builds on Shop", "Shop builds on it"), split.waiting.map { it.reason })
  }

  @Test
  fun `and one that only a starting server loads stays`() {
    val maps = plugin("Maps", isPaperPlugin = true)
    assertSplit(split(maps, project = on().copy(keepData = listOf("Maps"))), listOf("Maps"))
  }

  // ── Who builds on it ────────────────────────────────────────────────

  @Test
  fun `whoever builds on the project's plugin starts after it, with whoever builds on that`() {
    val split =
        split(
            plugin("Lines", softdepend = listOf("Shop")),
            plugin("Addon", depend = listOf("Lines")),
            plugin("Guide", softdepend = listOf("Market")),
            plugin("Vault"),
            plugin("Else"),
            project = on("Vault").copy(provides = listOf("Market")),
        )
    assertSplit(
        split,
        staying = listOf("Else"),
        beforePlugin = listOf("Vault"),
        afterPlugin = listOf("Lines", "Addon", "Guide"),
    )
    assertEquals(emptyList<PluginJar>(), split.neverStart)
  }

  @Test
  fun `so does one that it says to load before`() {
    assertSplit(
        split(plugin("Signs"), project = on().copy(loadbefore = listOf("Signs"))),
        afterPlugin = listOf("Signs"),
    )
  }

  @Test
  fun `one that also starts early waits for it all the same`() {
    assertSplit(
        split(
            plugin("Early", softdepend = listOf("Shop"), startsEarly = true),
            project = on(),
        ),
        afterPlugin = listOf("Early"),
    )
  }

  @Test
  fun `where each softly builds on the other, the project's goes by what it asks for itself`() {
    val lines = plugin("Lines", softdepend = listOf("Shop"))
    assertSplit(split(lines, project = on("Lines")), beforePlugin = listOf("Lines"))
    assertSplit(
        split(lines.copy(depend = listOf("Shop")), project = on("Lines")),
        afterPlugin = listOf("Lines"),
        message = "Paper would not load it any sooner",
    )
  }

  // ── Early starts ────────────────────────────────────────────────────

  @Test
  fun `a plugin with an early start waits too, and starts before the world`() {
    val split =
        split(
            plugin("Trains", depend = listOf("Lib")),
            plugin("Lib", softdepend = listOf("Core"), startsEarly = true),
            plugin("Core"),
            plugin("Generator", startsEarly = true),
            project = on("Trains"),
        )
    assertSplit(
        split,
        staying = listOf("Generator"),
        beforeWorld = listOf("Lib"),
        beforePlugin = listOf("Core", "Trains"),
    )
  }

  // ── Paper plugins ───────────────────────────────────────────────────

  @Test
  fun `a Paper plugin that is Bukkit's as well waits as that`() {
    val lib = plugin("BKCommonLib", startsEarly = true)
    val split =
        split(
            plugin("Train_Carts", softdepend = listOf("BKCommonLib", "Vault")),
            lib.forBoth(),
            project = on("Train_Carts", "BlueMap"),
        )
    assertSplit(split, beforeWorld = listOf("BKCommonLib"), beforePlugin = listOf("Train_Carts"))
  }

  @Test
  fun `one that is only Paper's stays, with everything it builds on`() {
    val split =
        split(
            plugin("Paper", softdepend = listOf("Vault"), isPaperPlugin = true),
            plugin("Vault", depend = listOf("Core")),
            plugin("Core"),
            plugin("Else", softdepend = listOf("Core")),
            project = on("Paper", "Else"),
        )
    assertSplit(split, listOf("Core", "Vault", "Paper"), beforePlugin = listOf("Else"))
  }

  @Test
  fun `and with one that has to load before it`() {
    val split =
        split(
            plugin("Setup", loadbefore = listOf("Paper")),
            plugin("Paper", isPaperPlugin = true),
            project = on("Setup"),
        )
    assertSplit(split, staying = listOf("Setup", "Paper"))
  }

  @Test
  fun `with an early start, it only keeps what it cannot load without`() {
    val split =
        split(
            plugin(
                "Early",
                depend = listOf("Core"),
                softdepend = listOf("Vault"),
                startsEarly = true,
                isPaperPlugin = true,
            ),
            plugin("Core"),
            plugin("Vault", softdepend = listOf("Early")),
            project = on("Vault", "Core", "Early"),
        )
    assertSplit(split, listOf("Core", "Early"), beforePlugin = listOf("Vault"))
  }

  @Test
  fun `one that cannot do without the project's plugin never starts, and keeps nobody`() {
    val guide = plugin("Guide", depend = listOf("Shop", "Vault"), isPaperPlugin = true)
    val split = split(guide, plugin("Vault"), project = on("Vault"))
    assertSplit(split, staying = listOf("Guide"), beforePlugin = listOf("Vault"))
    assertEquals(listOf("Guide"), split.neverStart.map { it.descriptor.name })
    val both = split(guide, plugin("Vault", depend = listOf("Shop")), project = on())
    assertSplit(both, staying = listOf("Guide"), afterPlugin = listOf("Vault"))
    val needsGuide = split(guide, plugin("Maps", depend = listOf("Guide")), project = on())
    assertSplit(needsGuide, staying = listOf("Guide", "Maps"))
    assertEquals(listOf("Guide", "Maps"), needsGuide.neverStart.map { it.descriptor.name })
    // What Paper insists on, its plugin.yml may not.
    val maps = plugin("Maps", depend = listOf("Shop"), isPaperPlugin = true)
    val needsMaps = plugin("Guide", depend = listOf("Maps"), isPaperPlugin = true)
    val either = maps.copy(forBukkit = plugin("Maps", softdepend = listOf("Shop")))
    val needed = split(either, needsMaps, project = on())
    assertSplit(needed, staying = listOf("Guide"), afterPlugin = listOf("Maps"))
    assertEquals(listOf("Guide"), needed.neverStart.map { it.descriptor.name })
    val optional = guide.copy(depend = emptyList(), softdepend = listOf("Shop"))
    assertEquals(emptyList<PluginJar>(), split(optional, project = on()).neverStart)
  }

  // ── Circles ─────────────────────────────────────────────────────────

  @Test
  fun `two that build on each other are both there`() {
    val split =
        split(
            plugin("A", softdepend = listOf("B")),
            plugin("B", softdepend = listOf("A")),
            project = on("A"),
        )
    assertSplit(split, beforePlugin = listOf("B", "A"))
  }

  @Test
  fun `in a circle, nobody loads before its depend`() {
    val core = plugin("Core", softdepend = listOf("Addon"))
    val addon = plugin("Addon", depend = listOf("Core"))
    assertSplit(split(core, addon, project = on("Core")), beforePlugin = listOf("Core", "Addon"))
    assertSplit(
        split(
            plugin("A_Core", softdepend = listOf("Bridge")),
            plugin("Bridge", softdepend = listOf("Addon")),
            plugin("Addon", depend = listOf("A_Core")),
            project = on("A_Core"),
        ),
        beforePlugin = listOf("Bridge", "A_Core", "Addon"),
        message = "a longer one",
    )
    assertSplit(
        split(
            plugin("A", depend = listOf("B")),
            plugin("B", depend = listOf("A")),
            project = on("A"),
        ),
        beforePlugin = listOf("B", "A"),
        message = "which Paper takes neither of",
    )
  }

  // ── All of them ─────────────────────────────────────────────────────

  @Test
  fun `any plugins can be put in the order that each needs`() {
    val plugins =
        listOf(
            plugin("A", depend = listOf("B"), softdepend = listOf("Gone")),
            plugin("B", softdepend = listOf("C")),
            plugin("C", startsEarly = true),
        )
    val ordered = PluginClassifier.inLoadOrder(plugins.map { pluginJar(it) })
    assertEquals(listOf("C", "B", "A"), ordered.map { it.descriptor.name })
  }

  @Test
  fun `of two with one name or one file, only the server can say which it takes`() {
    val vault = plugin("Vault")
    val sameName = listOf(pluginJar(vault, "a.jar"), pluginJar(plugin("vault"), "b.jar"))
    val sameFile = listOf(pluginJar(vault, "a.jar"), pluginJar(plugin("Else"), "A.jar"))
    assertNull(PluginClassifier.split(sameName, on("Vault")))
    assertNull(PluginClassifier.split(sameFile, on("Vault")))
    assertNull(PluginClassifier.split(listOf(pluginJar(plugin(".."))), on()), "a directory")
  }
}
