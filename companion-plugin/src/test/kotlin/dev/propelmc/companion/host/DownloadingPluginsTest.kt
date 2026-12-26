package dev.propelmc.companion.host

import com.google.gson.Gson
import dev.propelmc.companion.testing.JarServer
import dev.propelmc.companion.testing.SampleLog
import dev.propelmc.companion.testing.recordingLogger
import java.io.File
import org.bukkit.event.HandlerList
import org.bukkit.plugin.Plugin
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.mockbukkit.mockbukkit.MockBukkit

/** [Dependencies] in a server that plugins start in once, only to download what they need. */
class DownloadingPluginsTest {

  @TempDir lateinit var root: File
  private val logged = mutableListOf<String>()
  private val exits = mutableListOf<Int>()
  private lateinit var server: JarServer
  private val console
    get() = File(root, "console")

  private val waiting
    get() = File(root, ".propel-dev/waiting")

  @AfterEach fun tearDown() = MockBukkit.unmock()

  private fun nextServer() {
    if (MockBukkit.isMocked()) MockBukkit.unmock()
    HandlerList.unregisterAll()
    server = JarServer(MockBukkit.mock(), root)
    server.install("Companion")
  }

  private fun plugin(name: String): Plugin = checkNotNull(server.pluginManager.getPlugin(name))

  private fun start(vararg plugins: String): Dependencies {
    server.start(*plugins, "Companion")
    val dependencies = Dependencies(server, recordingLogger(logged), waiting, console, exits::add)
    dependencies.serverStarted(plugin("Companion"))
    return dependencies
  }

  /** The first start, for the jars of [plugins] that are listed. */
  private fun firstStart(vararg plugins: String): Dependencies {
    waiting.mkdirs()
    val list = Gson().toJson(plugins.map { "$it.jar" })
    File(waiting, "downloading.json").writeText(list)
    return start(*plugins)
  }

  private fun jars() = root.resolve("plugins").list().orEmpty().filter { ".jar" in it }.sorted()

  @Test
  fun `the next start has only what they made`() {
    nextServer()
    server.install("Economy")
    server.install("Perms", "depend: [Economy]\n")
    val downloaded = File(root, "plugins/Perms/libs/driver.jar")
    downloaded.parentFile.mkdirs()
    downloaded.writeText("downloaded")

    val first = firstStart("Economy", "Perms")
    SampleLog.reset()
    first.setAside(plugin("Companion"))

    assertEquals(listOf("disable Perms", "disable Economy"), SampleLog.events)
    assertEquals(listOf("Companion.jar"), jars())
    assertEquals("downloaded", downloaded.readText())
    assertEquals(emptyList<Int>(), exits)

    nextServer()
    val next = start()
    assertTrue(next.areToCome, "it is like a server that never had any")
    assertEquals(emptyList<String>(), next.names)
    assertEquals(emptyList<String>(), waiting.list().orEmpty().toList())
  }

  @Test
  fun `the server may stop them before the companion`() {
    nextServer()
    server.install("Perms")
    val first = firstStart("Perms")
    server.pluginManager.disablePlugin(plugin("Perms"))

    first.setAside(plugin("Companion"))

    assertEquals(emptyList<Int>(), exits, "$logged")
    assertEquals(listOf("Companion.jar"), jars())
  }

  @Test
  fun `where one of them does not come up, the server fails, so that nobody starts from it`() {
    nextServer()
    server.install("Economy")
    server.install("Perms", "version: failing\n")
    console.writeText("its kernel\n")

    firstStart("Economy", "Perms").setAside(plugin("Companion"))

    assertEquals(listOf(1), exits)
    val problem = "Nobody can start from this server, as this plugin did not run in it: Perms"
    assertEquals(listOf("its kernel", problem), console.readLines())
    assertEquals(1, logged.count { it.endsWith(problem) }, "$logged")
    assertEquals(listOf("Companion.jar", "Economy.jar", "Perms.jar"), jars())
  }

  @Test
  fun `one that is not in the list would run in every server, so this one fails as well`() {
    for (list in listOf("[]", "", "[\"Economy.jar\"]", "{")) {
      nextServer()
      server.install("Economy")
      server.install("Perms")
      val first = firstStart("Economy", "Perms")
      File(waiting, "downloading.json").writeText(list)
      exits.clear()

      first.setAside(plugin("Companion"))

      assertEquals(listOf(1), exits, list)
      assertEquals(listOf("Companion.jar", "Economy.jar", "Perms.jar"), jars())
    }
  }

  @Test
  fun `so it does where Paper did not even load one`() {
    nextServer()
    server.install("Perms", "depend: [Missing]\n")
    waiting.mkdirs()
    File(waiting, "downloading.json").writeText("[\"Perms.jar\"]")

    start().setAside(plugin("Companion"))

    assertEquals(listOf(1), exits)
  }
}
