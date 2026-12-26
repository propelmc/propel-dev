package dev.propelmc.cli.session

import dev.propelmc.cli.gradle.ProjectMetadata
import dev.propelmc.cli.propel.LogLine
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/** [StartLog] with what Paper 26.3 and 1.20.4 have logged, with most stack frames left out. */
internal class StartLogTest {
  private val shop =
      ProjectMetadata(
          jarPath = "build/libs/shop-1.0.jar",
          paperVersion = "26.3",
          mainClass = "com.example.shop.Shop",
          pluginName = "Shop",
          version = "1.0",
          logPrefix = "Harbour",
      )

  /** What is shown of [log], each entry with its lines. */
  private fun shown(log: String) = ofInterest(log.trimIndent().lines(), shop)

  private fun assertShown(log: String) = assertEquals(log.trimIndent().lines(), shown(log))

  private fun assertHidden(log: String) = assertEquals(emptyList<String>(), shown(log))

  @Test
  fun `the plugin's own errors are shown, whatever they call themselves`() {
    assertShown("[12:00:01 ERROR]: [Harbour] no money, so there is no shop")
    assertShown(
        """
        [12:00:01 ERROR]: [com.example.shop.Boats] Could not read the boats
        java.lang.IllegalStateException: no harbour
        	at shop-1.0.jar//com.example.shop.Boats.read(Boats.java:9) ~[shop-1.0.jar:?]
        Caused by: java.io.IOException: boats.yml is empty
        	... 3 more
        """
    )
    assertShown(
        """
        [12:00:01 ERROR]: [Database] Failed to connect
        java.net.ConnectException: Connection refused
        """
    )
    // As Paper has it from Throwable.printStackTrace, with a stamp for each line.
    assertShown(
        """
        [12:00:01 WARN]: java.lang.IllegalStateException: no money
        [12:00:01 WARN]: 	at shop-1.0.jar//com.example.shop.Shop.onEnable(Shop.java:12)
        [12:00:01 WARN]: 	at org.bukkit.plugin.java.JavaPlugin.setEnabled(JavaPlugin.java:279)
        """
    )
    assertShown("[12:00:01 ERROR]: [Harbour] [STDERR] no money")
    assertShown("[12:00:01 WARN]: Failed to connect\njava.net.ConnectException: Connection refused")
  }

  @Test
  fun `what is only INFO is shown if it is about the plugin`() {
    assertShown("[12:00:01 INFO]: [Shop] Enabling Shop v1.0")
    assertShown("[12:00:01 INFO]: [Harbour] 3 shops are open")
    assertShown("[12:00:01 INFO]: [com.example.shop.Boats] 2 boats")
    assertShown(
        """
        [12:00:01 INFO]: [Boats] It goes on without them
        java.io.IOException: boats.yml is empty
        	at shop-1.0.jar//com.example.shop.Boats.read(Boats.java:9) ~[shop-1.0.jar:?]
        """
    )
    assertHidden(
        """
        [12:00:01 INFO]: Starting minecraft server version 26.3
        [12:00:01 INFO]: [com.example.lib.Money] ready
        [12:00:01 INFO]: [PluginInitializerManager] Bukkit plugins (2):
         - Library (1), PropelDev (0.2.1)
        """
    )
  }

  @Test
  fun `what every server warns of is not shown`() {
    assertHidden(
        """
        [propel-guard] java.util.Timer scheduling clock -> monotonic
        OpenJDK 64-Bit Server VM warning: Sharing is only supported for boot loader classes
        [12:00:01 WARN]: Failed to connect
        com.mojang.authlib.exceptions.MinecraftClientException: Failed to read from https://…
        	at com.mojang.authlib.minecraft.client.MinecraftClient.get(MinecraftClient.java:65)
        [12:00:01 WARN]: Services are unavailable, unable to fetch uri for AUTHENTICATION/getPublicKeys
        [12:00:01 WARN]: ****************************
        [12:00:01 WARN]: YOU ARE RUNNING THIS SERVER AS AN ADMINISTRATIVE OR ROOT USER. THIS IS NOT ADVISED.
        [12:00:01 WARN]: ****************************
        [12:00:01 WARN]: **** SERVER IS RUNNING IN OFFLINE/INSECURE MODE!
        [12:00:01 WARN]: To change this, set "online-mode" to "true" in the server.properties file.
        [12:00:02 ERROR]: [PaperVersionFetcher] Error while parsing version list
        java.net.UnknownHostException: fill.papermc.io
        [12:00:02 ERROR]: *** Error obtaining version information! Cannot fetch version info ***
        [12:00:02 WARN]: [!] The timings profiler has been enabled but has been scheduled for removal
            We recommend installing the spark profiler as a replacement: https://spark.lucko.me/
        """
    )
  }

  @Test
  fun `Java's warnings are shown if the plugin is the reason`() {
    fun warning(jar: String) =
        """
        WARNING: A terminally deprecated method in sun.misc.Unsafe has been called
        WARNING: sun.misc.Unsafe::objectFieldOffset has been called by a.Mem (file:/srv/server/$jar)
        """
            .trimIndent()
    val list = "[12:00:01 INFO]: [PluginInitializerManager] Bukkit plugins (1):\n - Shop (1.0)"
    assertEquals(list.lines(), shown("$list\n${warning("libraries/joml-1.10.8.jar")}"))
    assertShown("$list\n${warning("plugins/shop-1.0.jar")}")
  }

  @Test
  fun `Fabric's lines are told apart as well, and those of a form that nobody knows are shown`() {
    assertHidden(
        """
        [12:00:00] [main/INFO]: Loading Minecraft 26.3 with Fabric Loader 0.18.4
        [12:00:01] [Server thread/INFO] (Minecraft) Starting minecraft server version 26.3
        """
    )
    assertShown(
        """
        [12:00:00] [main/ERROR]: Could not execute entrypoint stage 'main'
        java.lang.RuntimeException: no money
        [12:00:01] [Server thread/WARN] (shop) no money
        """
    )
    assertShown("12:00:00 | INFO | Starting minecraft server version 26.3\nand so on")
    assertShown("[12:00:00] Starting minecraft server version 26.3\nand so on")
  }

  // ── When it is shown ────────────────────────────────────────────────

  private val told = mutableListOf<String>()

  private fun startLog(end: Long) = StartLog(shop, end, told::add)

  private val lines =
      listOf(
          "[12:00:01 INFO]: Starting minecraft server version 26.3",
          "[12:00:02 ERROR]: [Database] no money",
          "[12:00:03 INFO]: somebody joined",
      )

  private fun StartLog.addAll() = lines.forEachIndexed { i, line ->
    add(LogLine(next = i + 1L, text = line))
  }

  @Test
  fun `it waits until the plugin is known to run, and for the rest of the start`() {
    val known = startLog(end = 2)
    known.addAll()
    assertEquals(emptyList<String>(), told)
    known.pluginRuns(true)
    assertEquals(lines.drop(1), told)

    told.clear()
    val early = startLog(end = 2)
    early.pluginRuns(true)
    early.add(LogLine(next = 1, text = lines[0]))
    assertEquals(emptyList<String>(), told)
    early.add(LogLine(next = 2, text = lines[1]))
    assertEquals(lines.subList(1, 2), told, "nothing else has to come")
    early.add(LogLine(next = 3, text = lines[2]))
    assertEquals(lines.drop(1), told)
  }

  @Test
  fun `all of the start is shown if the plugin does not run, or if nobody ever hears of it`() {
    startLog(end = 2).run {
      addAll()
      pluginRuns(false)
    }
    assertEquals(lines, told)

    told.clear()
    startLog(end = 2).run {
      addAll()
      close()
    }
    assertEquals(lines, told)
  }

  @Test
  fun `where nobody knows its end, nothing waits`() {
    startLog(end = 0).addAll()
    assertEquals(lines, told)
  }

  // ── Once it runs ────────────────────────────────────────────────────

  /** What is shown of [log] once the server runs, line by line and at the end. */
  private fun shownLater(log: String): List<String> {
    told.clear()
    RunningLog(told::add).use { running -> log.trimIndent().lines().forEach(running::add) }
    return told.toList()
  }

  @Test
  fun `that it gets to none of Mojang's addresses is not shown later either`() {
    val trace =
        """
        [12:00:03 WARN]: Failed to connect
        com.mojang.authlib.exceptions.MinecraftClientException: Failed to read from https://…
        	at com.mojang.authlib.minecraft.client.MinecraftClient.get(MinecraftClient.java:65)
        Caused by: java.net.UnknownHostException: discovery.minecraftservices.com
        	... 9 more
        """
            .trimIndent()
    assertEquals(emptyList<String>(), shownLater(trace))
    assertEquals(lines, shownLater("${lines[0]}\n${lines[1]}\n$trace\n${lines[2]}"))
    assertEquals(lines.take(1), shownLater("$trace\n$trace\n${lines[0]}"))
  }

  @Test
  fun `another one that finds no connection is shown, with all below it and in its place`() {
    for (log in
        listOf(
            "[12:00:03 WARN]: Failed to connect\njava.net.ConnectException: Connection refused",
            "[12:00:03 WARN]: Failed to connect\n[12:00:03 WARN]: Failed to connect",
            "[12:00:03 WARN]: Failed to connect\n[12:00:04 INFO]: somebody joined",
            "[12:00:03 WARN]: Failed to connect",
            "[12:00:03 ERROR]: [Harbour] Failed to connect\ncom.mojang.authlib.Boom: no",
            "[12:00:03 ERROR]: [Harbour] It has none\ncom.mojang.authlib.Boom: no\n\tat a.B.c()",
        )) {
      assertEquals(log.lines(), shownLater(log))
    }
  }
}
