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

  /** The names of the plugins that stay, and of those that wait. */
  private fun split(
      vararg plugins: PluginDescriptor,
      buildsOn: List<String>,
  ): Pair<List<String>, List<String>> {
    val split = PluginClassifier.split(plugins.map { pluginJar(it) }, buildsOn)!!
    return split.staying.map { it.descriptor.name } to split.waiting.map { it.descriptor.name }
  }

  @Test
  fun `TransitMap's way - TrainCarts waits, and BKCommonLib starts with the server`() {
    assertEquals(
        listOf("BKCommonLib") to listOf("Train_Carts"),
        split(
            plugin("Train_Carts", softdepend = listOf("BKCommonLib", "Vault")),
            plugin("BKCommonLib", startsEarly = true, isPaperPlugin = true),
            buildsOn = listOf("Train_Carts", "BlueMap"),
        ),
    )
  }

  @Test
  fun `everything that what it builds on builds on waits too, each before whoever needs it`() {
    assertEquals(
        listOf("Else") to listOf("Core", "Vault", "Economy"),
        split(
            plugin("Economy", depend = listOf("Vault")),
            plugin("Else"),
            plugin("Vault", softdepend = listOf("Core", "Missing")),
            plugin("Core"),
            buildsOn = listOf("Economy"),
        ),
    )
  }

  @Test
  fun `so does whoever else builds on one of them`() {
    assertEquals(
        emptyList<String>() to listOf("Vault", "Shops", "ShopsAddon"),
        split(
            plugin("ShopsAddon", depend = listOf("Shops")),
            plugin("Shops", depend = listOf("Vault")),
            plugin("Vault"),
            buildsOn = listOf("Vault"),
        ),
    )
  }

  @Test
  fun `and one that says it loads before them`() {
    assertEquals(
        emptyList<String>() to listOf("Setup", "Vault"),
        split(
            plugin("Vault"),
            plugin("Setup", loadbefore = listOf("Vault")),
            buildsOn = listOf("Vault"),
        ),
    )
  }

  @Test
  fun `a plugin is known by what it provides, in any case`() {
    assertEquals(
        emptyList<String>() to listOf("NewVault", "Economy"),
        split(
            plugin("Economy", depend = listOf("vault")),
            plugin("NewVault", provides = listOf("Vault")),
            buildsOn = listOf("ECONOMY"),
        ),
    )
  }

  @Test
  fun `nobody waits for a plugin with an early start, and what it needs stays with it`() {
    assertEquals(
        listOf("Core", "Early") to listOf("Vault"),
        split(
            plugin(
                "Early",
                depend = listOf("Core"),
                softdepend = listOf("Vault"),
                startsEarly = true,
            ),
            plugin("Core"),
            plugin("Vault", softdepend = listOf("Early")),
            buildsOn = listOf("Vault", "Core", "Early"),
        ),
    )
  }

  @Test
  fun `a Paper plugin stays, with everything it builds on`() {
    assertEquals(
        listOf("Core", "Vault", "Paper") to listOf("Else"),
        split(
            plugin("Paper", softdepend = listOf("Vault"), isPaperPlugin = true),
            plugin("Vault", depend = listOf("Core")),
            plugin("Core"),
            plugin("Else", softdepend = listOf("Core")),
            buildsOn = listOf("Paper", "Else"),
        ),
    )
  }

  @Test
  fun `one that has to load before a Paper plugin stays for it`() {
    assertEquals(
        listOf("Setup", "Paper") to emptyList<String>(),
        split(
            plugin("Setup", loadbefore = listOf("Paper")),
            plugin("Paper", isPaperPlugin = true),
            buildsOn = listOf("Setup"),
        ),
    )
  }

  @Test
  fun `a plugin that nobody installed is nobody who could wait`() {
    assertEquals(
        listOf("Vault") to emptyList<String>(),
        split(plugin("Vault", softdepend = listOf("Missing")), buildsOn = listOf("LuckPerms")),
    )
  }

  @Test
  fun `a plugin that builds on none has none wait`() {
    assertEquals(
        listOf("Vault") to emptyList<String>(),
        split(plugin("Vault"), buildsOn = emptyList()),
    )
  }

  @Test
  fun `two that build on each other are both there`() {
    assertEquals(
        emptyList<String>() to listOf("B", "A"),
        split(
            plugin("A", softdepend = listOf("B")),
            plugin("B", softdepend = listOf("A")),
            buildsOn = listOf("A"),
        ),
    )
  }

  @Test
  fun `of two with one name or one file, only the server can say which it takes`() {
    val vault = plugin("Vault")
    val sameName = listOf(pluginJar(vault, "a.jar"), pluginJar(plugin("vault"), "b.jar"))
    val sameFile = listOf(pluginJar(vault, "a.jar"), pluginJar(plugin("Else"), "A.jar"))
    assertNull(PluginClassifier.split(sameName, listOf("Vault")))
    assertNull(PluginClassifier.split(sameFile, listOf("Vault")))
    assertNull(PluginClassifier.split(listOf(pluginJar(plugin(".."))), emptyList()), "a directory")
  }
}
