package dev.propelmc.companion.host

import dev.propelmc.companion.testing.JarServer
import dev.propelmc.companion.testing.SampleLog
import dev.propelmc.companion.testing.pluginJar
import dev.propelmc.companion.testing.recordingLogger
import java.io.File
import org.bukkit.event.HandlerList
import org.bukkit.plugin.Plugin
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.mockbukkit.mockbukkit.MockBukkit

/**
 * [Dependencies] through the starts that a server has: the one that downloads, the one for the
 * snapshot, and what is restored from it. Plugins are loaded from real jars.
 */
class DependenciesTest {

  @TempDir lateinit var root: File
  private val logged = mutableListOf<String>()
  private val logger = recordingLogger(logged)
  private lateinit var server: JarServer
  private val waiting
    get() = File(root, ".propel-dev/waiting")

  private val companion: Plugin
    get() = checkNotNull(server.pluginManager.getPlugin("Companion"))

  @BeforeEach fun setUp() = nextServer()

  @AfterEach fun tearDown() = MockBukkit.unmock()

  private fun nextServer() {
    if (MockBukkit.isMocked()) MockBukkit.unmock()
    HandlerList.unregisterAll()
    server = JarServer(MockBukkit.mock(), root)
    SampleLog.reset()
  }

  private fun dependencies(wait: Boolean = true) = Dependencies(server, logger, waiting, wait)

  private fun jars(directory: File = server.pluginsFolder) =
      directory.list().orEmpty().filter { it.endsWith(".jar") }.sorted()

  private fun data(plugin: String, text: String) =
      File(root, "plugins/$plugin/data.txt").apply { parentFile.mkdirs() }.writeText(text)

  /** Starts the server with [order], the companion last, and stops it as Propel does. */
  private fun firstStart(vararg order: String) {
    server.start(*order, "Companion")
    val dependencies = dependencies()
    dependencies.serverStarted(companion)
    assertEquals(emptyList<String>(), dependencies.names)
    SampleLog.events.clear()
    dependencies.setAside(companion)
  }

  /** The start for the snapshot, for which Paper takes whatever is in `plugins`. */
  private fun secondStart(vararg order: String): Dependencies {
    nextServer()
    server.start(*order, "Companion")
    SampleLog.events.clear()
    return dependencies().also { it.serverStarted(companion) }
  }

  private fun trainsAndTheirs() {
    server.install("Core", "load: STARTUP\nsoftdepend: [Trains]\n")
    server.install("Economy")
    server.install("Trains", "depend: [Core]\nsoftdepend: [Economy, Gone]\n")
    server.install("Coasters", "softdepend: [Trains]\n")
    server.install("Chat", "softdepend: [Core]\n")
    server.install("Companion", "softdepend: [Trains, Missing]\n")
  }

  private val everything = arrayOf("Core", "Economy", "Trains", "Coasters", "Chat")

  // ── Set aside ───────────────────────────────────────────────────────

  @Test
  fun `the first start ends without what the plugin builds on and what builds on that`() {
    trainsAndTheirs()

    firstStart(*everything)

    assertEquals(listOf("Chat.jar", "Companion.jar", "Core.jar"), jars())
    assertEquals(listOf("Coasters.jar", "Economy.jar", "Trains.jar"), jars(waiting))
    assertEquals(
        listOf("disable Coasters", "disable Trains", "disable Economy"),
        SampleLog.events,
        "each is stopped before its jar goes, and before the ones it builds on",
    )
  }

  @Test
  fun `they start once, in their order, when their data is there`() {
    trainsAndTheirs()
    data("Trains", "what the first start made")
    firstStart(*everything)

    val dependencies = secondStart(*everything)
    assertEquals(listOf("Economy", "Trains", "Coasters"), dependencies.names)
    assertFalse(dependencies.haveStarted)
    assertNull(server.pluginManager.getPlugin("Trains"), "the snapshot is without them")
    data("Trains", "what the last server had")
    dependencies.start()

    assertEquals(
        listOf(
            "load Economy with nothing",
            "load Trains with what the last server had",
            "load Coasters with nothing",
            "enable Economy with nothing",
            "enable Trains with what the last server had",
            "enable Coasters with nothing",
        ),
        SampleLog.events,
    )
    assertTrue(dependencies.haveStarted)
    assertTrue(dependencies.names.all(dependencies::cameUp))
    assertNull(dependencies.failedOf(dependencies.names))
    assertTrue("Trains.jar" in jars(), "it is where a plugin belongs")

    SampleLog.events.clear()
    dependencies.start()
    assertEquals(emptyList<String>(), SampleLog.events, "one start per server")
  }

  @Test
  fun `their permissions are registered, as Paper does when it enables them`() {
    server.install("Trains", "permissions:\n  trains.build:\n    default: op\n")
    server.install("Companion", "softdepend: [Trains]\n")
    firstStart("Trains")

    secondStart().start()

    assertEquals("trains.build", server.pluginManager.getPermission("trains.build")?.name)
  }

  @Test
  fun `a plugin that puts another in its place is enabled as that one`() {
    server.install("Trains")
    server.install("Companion", "softdepend: [Trains]\n")
    firstStart("Trains")
    val dependencies = secondStart()
    val real = MockBukkit.createMockPlugin("Trains")
    server.pluginManager.disablePlugin(real)
    SampleLog.onLoad = { server.register("Trains", real) }

    dependencies.start()

    assertSame(real, server.pluginManager.getPlugin("Trains"))
    assertTrue(real.isEnabled)
    assertTrue(dependencies.cameUp("Trains"))
    assertEquals(listOf("load Trains with nothing"), SampleLog.events)
  }

  @Test
  fun `their commands are in the help, which Paper has filled by then`() {
    server.install("Trains", "commands:\n  Train:\n    description: Runs one\n")
    server.install("Companion", "softdepend: [Trains]\n")
    firstStart("Trains")

    secondStart().start()

    assertEquals("Runs one", server.helpMap.getHelpTopic("/train")?.shortText)
  }

  @Test
  fun `one that asks to be loaded before another counts as that one's softdepend`() {
    server.install("Trains", "loadbefore: [Shops]\n")
    server.install("Shops")
    server.install("Companion", "softdepend: [Trains]\n")

    firstStart("Trains", "Shops")

    assertEquals(listOf("Trains", "Shops"), secondStart().names, "Shops must not start without it")
  }

  @Test
  fun `in a circle, each is loaded after its depend`() {
    server.install("Trains", "softdepend: [Addon]\n")
    server.install("Addon", "depend: [Trains]\n")
    server.install("Companion", "softdepend: [Trains]\n")

    firstStart("Addon", "Trains") // As Paper may have them, which loads both at once.

    assertEquals(listOf("Trains", "Addon"), secondStart().names)
  }

  // ── Who stays ───────────────────────────────────────────────────────

  @Test
  fun `a Paper plugin cannot be loaded later, so it stays with what it builds on`() {
    server.install("Economy")
    server.install("Trains", "depend: [Economy]\n")
    server.install("Maps")
    server.install("Modern", "softdepend: [Trains]\n", paperYml = "name: Modern\n")
    server.install("Companion", "softdepend: [Maps, Trains]\n")

    firstStart("Economy", "Trains", "Maps", "Modern")

    assertEquals(listOf("Maps.jar"), jars(waiting))
    assertEquals(listOf("Maps"), secondStart("Economy", "Trains", "Modern").names)
  }

  @Test
  fun `also with what Paper's description of it does not tell`() {
    for (name in listOf("Economy", "Trains", "Maps", "Boot")) server.install(name)
    server.install(
        "Modern",
        paperYml =
            """
            name: Modern
            dependencies:
              server:
                Economy: { join-classpath: false }
                Trains: { required: false, join-classpath: false }
              bootstrap:
                Boot: { required: true }
            """
                .trimIndent(),
    )
    server.install("Companion", "softdepend: [Maps, Economy, Trains, Boot]\n")

    firstStart("Economy", "Trains", "Maps", "Boot", "Modern")

    assertEquals(listOf("Maps.jar"), jars(waiting))
  }

  @Test
  fun `neither can one go that a plugin with an early start depends on`() {
    server.install("Trains")
    server.install("Early", "load: STARTUP\ndepend: [Trains]\n")
    server.install("Companion", "softdepend: [Trains]\n")

    firstStart("Trains", "Early")

    assertFalse(waiting.exists())
    assertTrue(companion.isEnabled)
    assertTrue("Trains.jar" in jars())
  }

  @Test
  fun `a plugin that did not come from a jar of the server's stays`() {
    server.install("Companion", "softdepend: [Trains]\n")
    server.register("Trains", MockBukkit.createMockPlugin("Trains"))

    firstStart()

    assertFalse(waiting.exists())
  }

  @Test
  fun `a jar that Paper translated is taken as Paper left it`() {
    server.install("Companion", "softdepend: [Trains]\n")
    val translated = File(server.pluginsFolder, ".paper-remapped/Trains.jar")
    translated.parentFile.mkdirs()
    pluginJar(translated, "Trains")
    server.pluginManager.loadPlugin(translated)
    File(server.pluginsFolder, "Trains.jar").writeText("as it was before")

    firstStart()

    assertEquals(listOf("Companion.jar"), jars())
    assertEquals(translated.length(), File(waiting, "Trains.jar").length())
  }

  @Test
  fun `a plugin without dependencies leaves everything as it is`() {
    server.install("Chat")
    server.install("Companion")

    firstStart("Chat")

    assertFalse(waiting.exists())
    assertEquals(emptyList<String>(), secondStart("Chat").names)
  }

  @Test
  fun `only the start before the snapshot's sets anything aside`() {
    server.install("Trains")
    server.install("Companion", "softdepend: [Trains]\n")
    firstStart("Trains")

    val dependencies = secondStart()
    dependencies.start()
    dependencies.setAside(companion)

    assertTrue("Trains.jar" in jars(), "a restored server just stops")
    assertFalse("disable Trains" in SampleLog.events)
  }

  @Test
  fun `what cannot be set aside stays, and is said so`() {
    server.install("Trains")
    server.install("Companion", "softdepend: [Trains]\n")
    waiting.parentFile.mkdirs()
    waiting.writeText("a file in the way")

    firstStart("Trains")

    assertTrue("Trains.jar" in jars())
    assertEquals(listOf("Could not set Trains aside"), logged)
    waiting.delete()
    assertEquals(emptyList<String>(), secondStart("Trains").names)
  }

  // ── What goes wrong ─────────────────────────────────────────────────

  @Test
  fun `one whose jar was there after all is left alone`() {
    server.install("Trains")
    server.install("Companion", "softdepend: [Trains]\n")
    firstStart("Trains")
    server.install("Trains")

    assertEquals(emptyList<String>(), secondStart("Trains").names)
  }

  @Test
  fun `one that fails is known, and the others start`() {
    server.install("Maps")
    server.install("Trains", "version: failing\n")
    server.install("Broken")
    server.install("Companion", "softdepend: [Maps, Trains, Broken]\n")
    firstStart("Maps", "Trains", "Broken")
    val dependencies = secondStart()
    pluginJar(File(waiting, "Broken.jar"), "Broken", "version: unloadable\n")

    dependencies.start()

    assertTrue(dependencies.cameUp("Maps"))
    assertFalse(dependencies.cameUp("Trains"))
    assertFalse(dependencies.cameUp("Broken"))
    assertEquals("Trains", dependencies.failedOf(listOf("Maps", "Trains")))
    assertEquals("Broken", dependencies.failedOf(listOf("Maps", "Broken")))
    assertNull(dependencies.failedOf(listOf("Maps", "Missing")))
    assertEquals(listOf("Could not load Broken"), logged)
  }

  @Test
  fun `one that fails is known by every name it goes by`() {
    server.install("OtherVault", "version: failing\nprovides: [Vault]\n")
    server.install("Companion", "softdepend: [vault]\n")
    firstStart("OtherVault")
    val disabled = secondStart().apply { start() }
    assertEquals("OtherVault", disabled.failedOf(listOf("vault")))

    File(waiting, "OtherVault.jar").delete()
    val missing = secondStart().apply { start() }
    assertEquals("OtherVault", missing.failedOf(listOf("vault")))
  }

  @Test
  fun `one that started with the server and failed is known, too`() {
    server.install("Early", "version: failing\nload: STARTUP\n")
    server.install("Companion", "softdepend: [Early]\n")
    firstStart("Early")

    val dependencies = secondStart("Early").apply { start() }

    assertEquals("Early", dependencies.failedOf(listOf("Early")))
    assertFalse("Early" in dependencies.names, "its data is nobody's to start over")
  }

  @Test
  fun `a jar that is gone, or a list that cannot be read, stops nobody`() {
    server.install("Trains")
    server.install("Companion", "softdepend: [Trains]\n")
    firstStart("Trains")
    File(waiting, "Trains.jar").delete()

    val dependencies = secondStart()
    dependencies.start()
    assertEquals("Trains", dependencies.failedOf(listOf("Trains")))

    File(waiting, "plugins.json").writeText("{ not a list")
    assertEquals(emptyList<String>(), secondStart().names)
    assertEquals(
        listOf("Could not load Trains", "Cannot tell which plugins were set aside"),
        logged,
    )
  }

  // ── Native ──────────────────────────────────────────────────────────

  @Test
  fun `natively nobody waits, and it is known who they are`() {
    trainsAndTheirs()
    server.install("Trains", "version: failing\ndepend: [Core]\n")
    server.start(*everything, "Companion")
    val dependencies = dependencies(wait = false)

    dependencies.serverStarted(companion)

    assertEquals(
        listOf("Core", "Trains", "Coasters", "Chat"),
        dependencies.names,
        "also one with an early start, as its data is there before it",
    )
    assertTrue(dependencies.haveStarted)
    assertTrue(dependencies.cameUp("Coasters"))
    assertFalse(dependencies.cameUp("Trains"))
    dependencies.setAside(companion)
    assertFalse(waiting.exists())
  }

  // ── The server has loaded ───────────────────────────────────────────

  @Test
  fun `who comes late hears that the server has loaded, and nobody twice`() {
    server.install("Chat")
    server.install("Deaf", "version: deaf\n")
    server.install("Trains")
    server.install("Companion", "softdepend: [Deaf, Trains]\n")
    server.install("Shop")
    firstStart("Chat", "Deaf", "Trains")
    val dependencies = secondStart("Chat", "Shop")
    dependencies.start()
    SampleLog.events.clear()

    dependencies.announceServerLoad(checkNotNull(server.pluginManager.getPlugin("Shop")))

    assertEquals(
        setOf("Shop hears STARTUP", "Deaf hears STARTUP", "Trains hears STARTUP"),
        SampleLog.events.toSet(),
    )
    assertEquals(3, SampleLog.events.size)
    assertEquals(listOf("Could not pass ServerLoadEvent to Deaf"), logged)
  }
}
