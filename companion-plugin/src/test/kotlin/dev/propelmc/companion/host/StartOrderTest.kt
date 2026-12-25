package dev.propelmc.companion.host

import dev.propelmc.companion.testing.AliasesServerMock
import dev.propelmc.companion.testing.FakeClassLoaderStorage
import dev.propelmc.companion.testing.JarServer
import dev.propelmc.companion.testing.SampleLog
import dev.propelmc.companion.testing.recordingLogger
import java.io.File
import org.bukkit.WorldCreator
import org.bukkit.event.HandlerList
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.mockbukkit.mockbukkit.MockBukkit

/** The whole start of a restored server: those that waited, and the developer's plugin Shop. */
class StartOrderTest {

  @TempDir lateinit var root: File
  private val logged = mutableListOf<String>()
  private lateinit var server: JarServer
  private lateinit var dependencies: Dependencies

  @BeforeEach
  fun setUp() {
    HandlerList.unregisterAll()
    SampleLog.reset()
    server = JarServer(MockBukkit.mock(AliasesServerMock()), root)
    server.start()
    val waiting = File(root, ".propel-dev/waiting")
    dependencies = Dependencies(server, recordingLogger(logged), waiting)
    dependencies.serverStarted(MockBukkit.createMockPlugin("Companion"))
    waiting.mkdirs()
    fun waits(name: String, start: LateStart, yml: String): WaitingPlugin {
      server.install(name, yml).renameTo(File(waiting, "$name.jar"))
      return WaitingPlugin(name, "$name.jar", start)
    }
    dependencies.haveWait(
        listOf(
            waits("Core", LateStart.BEFORE_WORLD, "load: STARTUP\n"),
            waits("Trains", LateStart.BEFORE_PLUGIN, "depend: [Core]\n"),
            waits("Signs", LateStart.AFTER_PLUGIN, "depend: [Shop]\n"),
        )
    )
  }

  @AfterEach fun tearDown() = MockBukkit.unmock()

  private fun replaceTrains(yml: String) =
      server.install("Trains", yml).copyTo(File(root, ".propel-dev/waiting/Trains.jar"), true)

  /** As the session has it: first the dev world, then the plugin. */
  private fun start(yml: String = ""): HostLoadResult {
    dependencies.startBeforeWorld()
    server.createWorld(WorldCreator("dev"))
    SampleLog.events += "the dev world is there"
    val jar = server.install("Shop", "softdepend: [Trains]\n$yml")
    val logger = recordingLogger(logged)
    val probe = ReflectionProbe.probe(server)
    return InnerPluginHost(server, javaClass.classLoader, probe, logger, dependencies) {}
        .handleRequest(HostLoadRequest("r", jar.path, "Shop"))
  }

  @Test
  fun `everybody's onLoad comes before anybody is enabled, but for an early start`() {
    val result = start()

    assertTrue(result is HostLoadResult.Ok, "$result")
    assertEquals(
        listOf(
            "load Core with nothing",
            "load Trains with nothing",
            "enable Core with nothing",
            "the dev world is there",
            "load Shop with nothing",
            "load Signs with nothing",
            "enable Trains with nothing",
            "enable Shop with nothing",
            "enable Signs with nothing",
        ),
        SampleLog.events.filter { "hears" !in it },
    )
    assertEquals(emptyList<HostNotRunning>(), dependencies.notRunning())
  }

  @Test
  fun `others see the plugin's classes from its onLoad on`() {
    val seen = mutableListOf<String>()
    SampleLog.onLoad = { plugin ->
      val shop = server.pluginManager.getPlugin("Shop")?.javaClass?.classLoader
      if (shop in FakeClassLoaderStorage.registered.map { it as ClassLoader }) seen += plugin.name
    }

    start()

    assertEquals(listOf("Shop", "Signs"), seen)
  }

  @Test
  fun `an onLoad that fails is in the log, and the plugin is enabled as with Paper`() {
    SampleLog.onLoad = { check(it.name != "Shop") { "made to fail" } }

    assertTrue(start() is HostLoadResult.Ok)

    assertEquals(listOf("Error initializing plugin 'Shop'"), logged)
  }

  @Test
  fun `one that cannot do without a plugin that fails is not enabled`() {
    replaceTrains("version: failing\n")

    val result = start("depend: [Trains]\n") as HostLoadResult.Failed

    assertEquals("Trains", result.failedDependency)
    assertTrue("enable Shop with nothing" !in SampleLog.events, "${SampleLog.events}")
  }

  @Test
  fun `its commands come after those of the plugins it builds on, which keep their names`() {
    replaceTrains("commands: { go: }\n")

    start("commands: { go: }\n")

    assertEquals("Trains", server.getPluginCommand("go")?.plugin?.name)
    assertEquals("Shop", server.getPluginCommand("shop:go")?.plugin?.name)
    assertNull(server.getPluginCommand("signs:go"))
  }
}
