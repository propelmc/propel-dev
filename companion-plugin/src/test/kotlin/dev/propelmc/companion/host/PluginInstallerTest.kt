package dev.propelmc.companion.host

import dev.propelmc.companion.CompanionIpc
import dev.propelmc.companion.HostTransferStatus
import dev.propelmc.companion.WorldSyncHandler
import dev.propelmc.companion.sync.BundleWriter
import dev.propelmc.companion.testing.GivingPlugin
import dev.propelmc.companion.testing.JarServer
import dev.propelmc.companion.testing.OpenPlugin
import dev.propelmc.companion.testing.SampleLog
import dev.propelmc.companion.testing.SamplePlugin
import dev.propelmc.companion.testing.pluginJar
import dev.propelmc.companion.testing.recordingLogger
import java.io.ByteArrayOutputStream
import java.io.File
import java.lang.reflect.Proxy
import java.util.jar.JarFile
import me.lucko.spark.bukkit.BukkitSparkPlugin
import org.bukkit.WorldCreator
import org.bukkit.event.HandlerList
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.mockbukkit.mockbukkit.MockBukkit

/** [PluginInstaller] in a server that has started with the companion alone. */
class PluginInstallerTest {

  @TempDir lateinit var root: File
  @TempDir lateinit var sent: File
  private val logged = mutableListOf<String>()
  private lateinit var server: JarServer
  private lateinit var dependencies: Dependencies
  private lateinit var installer: PluginInstaller
  private val answers = mutableListOf<HostPluginsInstalled>()

  private val ipc =
      Proxy.newProxyInstance(
          javaClass.classLoader,
          arrayOf(CompanionIpc::class.java),
      ) { _, method, arguments ->
        check(method.name == "sendPluginsInstalled") { "unexpected ${method.name}" }
        answers += arguments[0] as HostPluginsInstalled
        null
      } as CompanionIpc

  @BeforeEach
  fun setUp() {
    HandlerList.unregisterAll()
    SampleLog.reset()
    server = JarServer(MockBukkit.mock(), root)
    server.install("Companion")
    server.start("Companion")
    val logger = recordingLogger(logged)
    dependencies = Dependencies(server, logger, File(root, ".propel-dev/waiting"))
    dependencies.serverStarted(checkNotNull(server.pluginManager.getPlugin("Companion")))
    val now = { task: () -> Unit -> task() }
    val threads = WorldSyncHandler.Threads(main = now, background = now)
    installer = PluginInstaller(server, root, logger, ipc, threads, dependencies)
    SampleLog.events.clear()
  }

  @AfterEach fun tearDown() = MockBukkit.unmock()

  private fun jar(
      name: String,
      yml: String = "",
      paperYml: String? = null,
  ): File =
      pluginJar(
          File(sent, "$name.jar"),
          name,
          yml,
          paperYml = paperYml,
      )

  private fun install(
      now: List<File> = emptyList(),
      waiting: List<File> = emptyList(),
      files: Map<String, String> = emptyMap(),
  ): HostPluginsInstalled {
    val request =
        HostInstallPluginsRequest(
            "i",
            now.map { it.name },
            waiting.map { WaitingPlugin(it.nameWithoutExtension, it.name) },
        )
    val bundle = bundle {
      now.forEach { jar -> jar.inputStream().use { file("now/${jar.name}", it) } }
      waiting.forEach { jar -> jar.inputStream().use { file("waiting/${jar.name}", it) } }
      for ((path, text) in files) file("files/$path", text.byteInputStream())
    }
    return send(request, bundle)
  }

  private fun bundle(write: BundleWriter.() -> Unit): ByteArray =
      ByteArrayOutputStream().also { BundleWriter(it).apply(write).finish() }.toByteArray()

  private fun send(request: HostInstallPluginsRequest, bundle: ByteArray): HostPluginsInstalled {
    installer.handle(request, bundle.inputStream())
    val left = File(root, ".propel-dev").list().orEmpty().filter { it.startsWith("installing") }
    assertEquals(emptyList<String>(), left, "nothing half-unpacked may stay behind")
    return answers.single().also { answers.clear() }
  }

  private fun assertRefused(message: String, answer: HostPluginsInstalled) {
    assertEquals(HostTransferStatus.FAILED, answer.status)
    assertTrue(message in answer.message.orEmpty(), "${answer.message}")
  }

  // ── Plugins to run with ─────────────────────────────────────────────

  @Test
  fun `plugins are loaded in their order, find their files and hear that the server has loaded`() {
    val answer =
        install(
            now = listOf(jar("Chat"), jar("Core", "load: STARTUP\n")),
            files = mapOf("plugins/Chat/data.txt" to "from the project"),
        )

    assertEquals(HostTransferStatus.OK, answer.status, answer.message)
    assertEquals(listOf("Core", "Chat"), answer.loaded)
    assertEquals(emptyList<String>(), answer.dependencies)
    assertEquals(
        listOf(
            "load Chat with from the project",
            "load Core with nothing",
            "enable Core with nothing",
            "enable Chat with from the project",
        ),
        SampleLog.events.take(4),
        "a plugin with an early start is enabled first",
    )
    assertEquals(
        setOf("Core hears STARTUP", "Chat hears STARTUP"),
        SampleLog.events.drop(4).toSet(),
    )
  }

  @Test
  fun `a jar with both descriptors loses only the Paper one, and says its names`() {
    val both = jar("Trains", "api-version: '1.21'\n", paperYml = "name: Trains\nmain: $MAIN\n")

    val answer = install(now = listOf(both))

    assertEquals(listOf("Trains"), answer.loaded, answer.message)
    val entries = { file: File ->
      JarFile(file).use { jar ->
        jar.entries().asSequence().associate {
          it.name to jar.getInputStream(it).readBytes().toList()
        }
      }
    }
    assertEquals(
        entries(both) - "paper-plugin.yml",
        // Which says whose names it has, as it did not before.
        entries(File(server.pluginsFolder, "Trains.jar")).filterKeys { "META-INF" !in it },
    )
  }

  @Test
  fun `a plugin that needs the server's start is refused before anything runs`() {
    val answers =
        listOf("bootstrapper", "loader").map {
          install(now = listOf(jar("Core"), jar("Modern", paperYml = "name: Modern\n$it: a.B\n")))
        }

    for (answer in answers) assertRefused("only a starting server can load Modern.jar", answer)
    assertEquals(emptyList<String>(), SampleLog.events)
  }

  @Test
  fun `one that starts early hears of the worlds before the others are enabled`() {
    server.createWorld(WorldCreator("void"))
    install(now = listOf(jar("Chat"), jar("Core", "load: STARTUP\n")))
    assertEquals(
        listOf(
            "enable Core with nothing",
            "Core hears WorldInitEvent of void",
            "Core hears WorldLoadEvent of void",
            "enable Chat with nothing",
        ),
        SampleLog.events.drop(2).take(4),
    )
  }

  @Test
  fun `the answer leaves the plugins a tick, where any was loaded`() {
    val ticks = ArrayDeque<() -> Unit>()
    val threads = WorldSyncHandler.Threads(main = ticks::add, background = { it() })
    val installer = PluginInstaller(server, root, server.logger, ipc, threads, dependencies)
    fun handle(directory: String, jar: File, request: HostInstallPluginsRequest) =
        installer.handle(
            request,
            bundle { jar.inputStream().use { file("$directory/${jar.name}", it) } }.inputStream(),
        )

    val waiting = listOf(WaitingPlugin("Trains", "Trains.jar"))
    handle("waiting", jar("Trains"), HostInstallPluginsRequest("i", waiting = waiting))
    ticks.removeFirst()()
    assertEquals(HostTransferStatus.OK, answers.single().status, "a reload waits for this one")
    assertTrue(ticks.isEmpty())

    answers.clear()
    handle("now", jar("Chat"), HostInstallPluginsRequest("i", loadNow = listOf("Chat.jar")))
    ticks.removeFirst()()
    assertTrue(answers.isEmpty())
    ticks.removeFirst()()
    assertEquals(listOf("Chat"), answers.single().loaded)
  }

  @Test
  fun `one can give itself to another, as nobody's onLoad comes before all are there`() {
    val open = pluginJar(File(sent, "Open.jar"), "Open", main = OpenPlugin::class.java)
    val giving = pluginJar(File(sent, "Giving.jar"), "Giving", main = GivingPlugin::class.java)

    assertEquals(listOf("Open", "Giving"), install(now = listOf(open, giving)).loaded)
  }

  @Test
  fun `a class that is missing says so, and is no end of the server`() {
    SampleLog.onEnable = { throw NoClassDefFoundError("a/Missing") }
    assertRefused("NoClassDefFoundError: a/Missing", install(now = listOf(jar("Chat"))))
  }

  @Test
  fun `a Paper plugin alone is refused`() {
    val jar = File(sent, "Modern.jar")
    java.util.jar.JarOutputStream(jar.outputStream()).use {
      it.putNextEntry(java.util.jar.JarEntry("paper-plugin.yml"))
      it.write("name: Modern\n".toByteArray())
    }

    assertRefused("only a starting server can load Modern.jar", install(now = listOf(jar)))
  }

  @Test
  fun `one that does not load or enable is named`() {
    assertRefused(
        "'Broken.jar' did not load",
        install(now = listOf(jar("Fine"), jar("Broken", "version: unloadable\n"))),
    )
    assertRefused(
        "'Failing' did not enable",
        install(now = listOf(jar("Failing", "version: failing\n"))),
    )
    assertTrue(logged.any { "Could not install" in it }, "$logged")
  }

  @Test
  fun `a spark that the server passes over for its own is no failure`() {
    val main = BukkitSparkPlugin::class.java
    val spark = pluginJar(File(sent, "spark.jar"), "spark", main = main)

    assertEquals(listOf("Fine"), install(now = listOf(spark, jar("Fine"))).loaded)
  }

  @Test
  fun `a jar that is there already is not replaced`() {
    assertRefused("a 'Companion.jar' in this server", install(now = listOf(jar("Companion"))))
  }

  // ── Plugins that wait ───────────────────────────────────────────────

  @Test
  fun `those that wait start with the developer's plugin, and their data is asked for`() {
    val answer = install(waiting = listOf(jar("Economy"), jar("Trains")))

    assertEquals(HostTransferStatus.OK, answer.status, answer.message)
    assertEquals(emptyList<String>(), answer.loaded)
    assertEquals(listOf("Economy", "Trains"), answer.dependencies)
    assertFalse(dependencies.haveStarted)
    assertNull(server.pluginManager.getPlugin("Trains"))

    dependencies.startBeforePlugin()

    assertTrue(dependencies.cameUp("Trains"))
    assertNotNull(server.pluginManager.getPlugin("Economy"))
  }

  @Test
  fun `they can be sent again until they run, and not after that`() {
    install(waiting = listOf(jar("Economy")))
    assertEquals(listOf("Trains"), install(waiting = listOf(jar("Trains"))).dependencies)
    dependencies.startBeforePlugin()

    assertRefused("run already", install(waiting = listOf(jar("Economy"))))
  }

  @Test
  fun `a file may be in plugins itself, or a jar that a plugin has among its own`() {
    val files = mapOf("plugins/shared.yml" to "s", "plugins/Chat/addons/More.jar" to "m")

    assertEquals(HostTransferStatus.OK, install(files = files).status)

    assertEquals("s", File(root, "plugins/shared.yml").readText())
    assertEquals("m", File(root, "plugins/Chat/addons/More.jar").readText())
  }

  // ── What the CLI would never send ───────────────────────────────────

  @Test
  fun `a file has to be a plugin's`() {
    for (path in
        listOf(
            "server.properties",
            "plugins",
            "plugins/Other.jar",
            "plugins/update/Other.jar",
            ".propel-dev/x/y",
            "plugins/../a/b",
        )) {
      val request = HostInstallPluginsRequest("i")
      val bad = ByteArrayOutputStream().also { out -> rawBundle(out, "files/$path") }
      assertEquals(HostTransferStatus.FAILED, send(request, bad.toByteArray()).status, path)
    }
  }

  private companion object {
    val MAIN: String = SamplePlugin::class.java.name
  }

  /** What the writer itself would refuse. */
  private fun rawBundle(out: ByteArrayOutputStream, path: String) {
    val gzip = java.util.zip.GZIPOutputStream(out)
    java.io.DataOutputStream(gzip).apply {
      writeByte(1)
      writeUTF(path)
      writeInt(0)
      writeInt(0)
      writeByte(0)
      flush()
    }
    gzip.finish()
  }

  @Test
  fun `the jars have to be the announced ones`() {
    val unannounced = bundle { file("now/Extra.jar", "x".byteInputStream()) }
    val expected = "the jars are not the ones announced"
    assertRefused(expected, send(HostInstallPluginsRequest("i"), unannounced))
    assertRefused(
        expected,
        send(HostInstallPluginsRequest("i", loadNow = listOf("Missing.jar")), bundle {}),
    )
    val strange = listOf(WaitingPlugin("../Trains", "Trains.jar"))
    assertRefused(
        "cannot be one of a directory",
        send(
            HostInstallPluginsRequest("i", waiting = strange),
            bundle { file("waiting/Trains.jar", "x".byteInputStream()) },
        ),
    )
    assertRefused("deletes nothing", send(HostInstallPluginsRequest("i"), bundle { deleted("a") }))
  }
}
