package dev.propelmc.cli.session

import dev.propelmc.cli.ipc.NotRunning
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

/** [LoggedErrors] in what Paper 1.21.4 has logged, with most of its stack frames left out. */
internal class LoggedErrorsTest {

  private val log =
      """
      [04:41:49 INFO]: Using epoll channel type
      [04:41:49 ERROR]: [ModernPluginLoadingStrategy] Could not load 'plugins/.paper-remapped/Needs.jar' in 'plugins/.paper-remapped'
      org.bukkit.plugin.UnknownDependencyException: Unknown/missing dependency plugins: [Gone]. Please download and install these plugins to run 'Needs'.
      	at io.papermc.paper.plugin.entrypoint.strategy.modern.ModernPluginLoadingStrategy.loadProviders(ModernPluginLoadingStrategy.java:82) ~[paper-1.21.4.jar:1.21.4-232-12d8fe0]
      [04:41:49 ERROR]: [ModernPluginLoadingStrategy] Could not load plugin 'lame-1.0+a.jar' in folder 'plugins/.paper-remapped'
      org.bukkit.plugin.InvalidPluginException: Exception initializing main class `Lame'
      	at org.bukkit.plugin.java.PluginClassLoader.<init>(PluginClassLoader.java:106) ~[paper-api-1.21.4-R0.1-SNAPSHOT.jar:?]
      Caused by: java.lang.reflect.InvocationTargetException
      	... 10 more
      Caused by: java.lang.IllegalStateException: lame on purpose
      	at Lame.jar/Lame.<init>(Lame.java:1) ~[Lame.jar:?]
      	... 10 more
      [04:42:16 INFO]: Preparing spawn area: 2%
      [04:42:17 INFO]: [Broken] Enabling Broken v1
      [04:42:17 ERROR]: Error occurred while enabling Broken v1 (Is it up to date?)
      java.lang.IllegalStateException: broken on purpose
      	at Broken.jar/Broken.onEnable(Broken.java:1) ~[Broken.jar:?]
      [04:42:17 INFO]: [Broken] Disabling Broken v1
      [04:42:17 ERROR]: [PropelDev] Could not load Trains
      java.io.IOException: only a starting server can load Trains.jar
      """
          .trimIndent()
          .lines()

  private fun of(name: String, jar: String? = null, more: List<String> = emptyList()) =
      LoggedErrors(log + more).of(NotRunning(name, jar))

  @Test
  fun `the reason is what the exception goes back to`() {
    assertEquals("IllegalStateException: broken on purpose", of("Broken"))
    assertEquals("IllegalStateException: lame on purpose", of("Lame", "lame-1.0+a.jar"))
    assertEquals(
        "UnknownDependencyException: Unknown/missing dependency plugins: [Gone]. Please download " +
            "and install these plugins to run 'Needs'.",
        of("Needs", "Needs.jar"),
    )
  }

  @Test
  fun `the place is the first in the plugin's own code, best where it all began`() {
    val trace =
        """
        [04:43:00 ERROR]: Error occurred while enabling Shop v1 (Is it up to date?)
        java.lang.RuntimeException: no shop
        	at me.dev.shop.Shop.onEnable(Shop.java:22) ~[?:?]
        	at org.bukkit.plugin.java.JavaPlugin.setEnabled(JavaPlugin.java:279) ~[paper-api.jar:?]
        Caused by: java.io.IOException: no file
        	at java.base/java.io.Files.read(Files.java:1) ~[?:?]
        	at shop.jar/me.dev.shop.store.Store.<init>(Store.java:7) ~[shop.jar:?]
        	... 3 more
        [04:43:00 INFO]: [Shop] Disabling Shop v1
        """
            .trimIndent()
            .lines()
    fun place(vararg packages: String) =
        LoggedErrors(log + trace).placeOf(NotRunning("Shop"), packages.toList())
    assertEquals("me.dev.shop.store.Store.<init>(Store.java:7)", place("me.dev.shop"))
    assertEquals("me.dev.shop.Shop.onEnable(Shop.java:22)", place("me.dev.shop.Shop"))
    assertNull(place("me.dev.sho"))
    assertNull(place())
    assertNull(LoggedErrors(log).placeOf(NotRunning("Shop"), listOf("me.dev.shop")))
  }

  @Test
  fun `also what the companion says of a plugin`() {
    assertEquals(
        "IOException: only a starting server can load Trains.jar",
        of("Trains", "Trains.jar"),
    )
  }

  @Test
  fun `of an error like it, the last one counts`() {
    val again =
        listOf(
            "[05:00:00 ERROR]: Error occurred while enabling Broken v1 (Is it up to date?)",
            "java.lang.NullPointerException",
        )
    assertEquals("NullPointerException", of("Broken", more = again))
  }

  @Test
  fun `another plugin's error is not taken for it`() {
    assertNull(of("Brok"))
    assertNull(of("roken"))
    assertNull(of("Other", "1.0+a.jar"))
    assertNull(of("Train", "Train.jar"))
  }

  @Test
  fun `a message without an exception has no reason, and a long one is cut`() {
    val noTrace =
        listOf(
            "[05:00:00 ERROR]: Error occurred while enabling Maps v1 (Is it up to date?)",
            "[05:00:00 INFO]: Done",
            "Caused by: something else",
        )
    assertNull(of("Maps", more = noTrace))

    val long = listOf(noTrace.first(), "a.b.Error: ${"x".repeat(500)}")
    assertEquals("Error: " + "x".repeat(193) + "...", of("Maps", more = long))
  }
}
