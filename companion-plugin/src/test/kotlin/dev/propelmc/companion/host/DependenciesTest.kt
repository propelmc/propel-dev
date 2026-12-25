package dev.propelmc.companion.host

import com.google.gson.Gson
import dev.propelmc.companion.testing.GivingPlugin
import dev.propelmc.companion.testing.JarServer
import dev.propelmc.companion.testing.OpenPlugin
import dev.propelmc.companion.testing.SampleLog
import dev.propelmc.companion.testing.SamplePlugin
import dev.propelmc.companion.testing.listAsWaiting
import dev.propelmc.companion.testing.pluginJar
import dev.propelmc.companion.testing.recordingLogger
import java.io.File
import org.bukkit.WorldCreator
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

  private fun nextServer(isOld: Boolean = false) {
    if (MockBukkit.isMocked()) MockBukkit.unmock()
    HandlerList.unregisterAll()
    server = JarServer(MockBukkit.mock(), root, isOld)
    SampleLog.reset()
  }

  private fun dependencies() = Dependencies(server, logger, waiting)

  /** Somebody develops the plugin Shop, which builds on these. Without it, the server is native. */
  private fun develops(
      vararg softdepend: String,
      depend: List<String> = emptyList(),
      loadbefore: List<String> = emptyList(),
  ) {
    server.install("Companion")
    waiting.mkdirs()
    val shop =
        PluginNode("Shop", listOf("Market"), depend, softdepend.toList(), loadbefore = loadbefore)
    File(waiting, "project.json").writeText(Gson().toJson(shop))
  }

  /** The plugin itself, as the host loads it once those it builds on run. */
  private fun loadShop() = server.run(server.install("Shop", "provides: [Market]\n"))

  private fun assertNobodyWaits() = assertFalse(File(waiting, "plugins.json").exists())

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
  private fun secondStart(vararg order: String, isOld: Boolean = false): Dependencies {
    nextServer(isOld)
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
    server.install("Maps")
    develops("Trains", "Missing")
  }

  private val everything = arrayOf("Core", "Economy", "Trains", "Coasters", "Chat", "Maps")

  // ── Set aside ───────────────────────────────────────────────────────

  @Test
  fun `the first start ends without what the plugin builds on and what builds on that`() {
    trainsAndTheirs()

    firstStart(*everything)

    assertEquals(listOf("Companion.jar", "Maps.jar"), jars())
    assertEquals(
        listOf("Chat.jar", "Coasters.jar", "Core.jar", "Economy.jar", "Trains.jar"),
        jars(waiting),
    )
    assertEquals(
        listOf(
            "disable Coasters",
            "disable Trains",
            "disable Economy",
            "disable Chat",
            "disable Core",
        ),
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
    assertEquals(listOf("Core", "Chat", "Economy", "Trains", "Coasters"), dependencies.names)
    assertFalse(dependencies.haveStarted)
    assertTrue(dependencies.areToCome)
    assertNull(server.pluginManager.getPlugin("Trains"), "the snapshot is without them")
    data("Trains", "what the last server had")
    dependencies.startBeforePlugin()

    assertEquals(
        listOf(
            "load Core with nothing",
            "load Chat with nothing",
            "load Economy with nothing",
            "load Trains with what the last server had",
            "load Coasters with nothing",
            "enable Core with nothing",
            "enable Chat with nothing",
            "enable Economy with nothing",
            "enable Trains with what the last server had",
            "enable Coasters with nothing",
        ),
        SampleLog.events.filter { "hears" !in it },
    )
    assertTrue(dependencies.haveStarted)
    assertTrue(dependencies.names.all(dependencies::cameUp))
    assertNull(dependencies.failedOf(dependencies.names))
    assertTrue("Trains.jar" in jars(), "it is where a plugin belongs")

    SampleLog.events.clear()
    dependencies.startBeforePlugin()
    assertEquals(emptyList<String>(), SampleLog.events, "one start per server")
  }

  @Test
  fun `their permissions are registered, as Paper does when it enables them`() {
    server.install("Trains", "permissions:\n  trains.build:\n    default: op\n")
    develops("Trains")
    firstStart("Trains")

    secondStart().startBeforePlugin()

    assertEquals("trains.build", server.pluginManager.getPermission("trains.build")?.name)
  }

  /** ViaBackwards does so with ViaVersion. */
  private fun startOneThatGivesItselfToAnother(isOld: Boolean): Dependencies {
    server.install("Open", main = OpenPlugin::class.java)
    server.install("Giving", "depend: [Open]\n", main = GivingPlugin::class.java)
    develops("Giving")
    firstStart("Open", "Giving")
    return secondStart(isOld = isOld).apply { startBeforePlugin() }
  }

  @Test
  fun `all are there before anybody's onLoad, so that one can give itself to another`() {
    val dependencies = startOneThatGivesItselfToAnother(isOld = false)

    assertEquals(emptyList<HostNotRunning>(), dependencies.notRunning())
    assertFalse(SampleLog.isOpen, "and then it has its onLoad")
  }

  @Test
  fun `also on a Paper that only loads a directory`() {
    val dependencies = startOneThatGivesItselfToAnother(isOld = true)

    assertEquals(emptyList<HostNotRunning>(), dependencies.notRunning())
    assertEquals(listOf("Companion.jar", "Giving.jar", "Open.jar"), jars())
  }

  @Test
  fun `a plugin that puts another in its place is enabled as that one`() {
    server.install("Trains")
    develops("Trains")
    firstStart("Trains")
    val dependencies = secondStart()
    val real = MockBukkit.createMockPlugin("Trains")
    server.pluginManager.disablePlugin(real)
    SampleLog.onLoad = { server.register("Trains", real) }

    dependencies.startBeforePlugin()

    assertSame(real, server.pluginManager.getPlugin("Trains"))
    assertTrue(real.isEnabled)
    assertTrue(dependencies.cameUp("Trains"))
    assertEquals(listOf("load Trains with nothing"), SampleLog.events)
  }

  @Test
  fun `their commands are in the help, which Paper has filled by then`() {
    server.install("Trains", "commands:\n  Train:\n    description: Runs one\n")
    develops("Trains")
    firstStart("Trains")

    secondStart().startBeforePlugin()

    assertEquals("Runs one", server.helpMap.getHelpTopic("/train")?.shortText)
  }

  @Test
  fun `one that asks to be loaded before another counts as that one's softdepend`() {
    server.install("Trains", "loadbefore: [Shops]\n")
    server.install("Shops")
    develops("Trains")

    firstStart("Trains", "Shops")

    assertEquals(listOf("Trains", "Shops"), secondStart().names, "Shops must not start without it")
  }

  @Test
  fun `in a circle, each is loaded after its depend`() {
    server.install("Trains", "softdepend: [Addon]\n")
    server.install("Addon", "depend: [Trains]\n")
    develops("Trains")

    firstStart("Addon", "Trains") // As Paper may have them, which loads both at once.

    assertEquals(listOf("Trains", "Addon"), secondStart().names)
  }

  // ── Who stays ───────────────────────────────────────────────────────

  @Test
  fun `a Paper plugin that is nothing else stays, with what it builds on`() {
    server.install("Economy")
    server.install("Trains", "depend: [Economy]\n")
    server.install("Maps")
    val paper = "name: Modern\nbootstrapper: x\ndependencies: { server: { Trains: {} } }\n"
    server.install("Modern", paperYml = paper)
    develops("Maps", "Trains")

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
    develops("Maps", "Economy", "Trains", "Boot")

    firstStart("Economy", "Trains", "Maps", "Boot", "Modern")

    assertEquals(listOf("Maps.jar"), jars(waiting))
  }

  @Test
  fun `neither can one go that one with an early start depends on, which stays`() {
    server.install("Trains")
    server.install(
        "Early",
        "load: STARTUP\ndepend: [Trains]\n",
        paperYml =
            """
            name: Early
            load: STARTUP
            bootstrapper: x
            dependencies: { server: { Trains: {} } }
            """
                .trimIndent(),
    )
    develops("Trains")

    firstStart("Trains", "Early")

    assertNobodyWaits()
    assertTrue(companion.isEnabled)
    assertTrue("Trains.jar" in jars())
  }

  @Test
  fun `a plugin that did not come from a jar of the server's stays`() {
    develops("Trains")
    server.register("Trains", MockBukkit.createMockPlugin("Trains"))

    firstStart()

    assertNobodyWaits()
  }

  @Test
  fun `a jar that Paper translated is taken as Paper left it`() {
    develops("Trains")
    val translated = File(server.pluginsFolder, ".paper-remapped/Trains.jar")
    translated.parentFile.mkdirs()
    pluginJar(translated, "Trains")
    server.run(translated)
    File(server.pluginsFolder, "Trains.jar").writeText("as it was before")

    firstStart()

    assertEquals(listOf("Companion.jar"), jars())
    assertEquals(translated.length(), File(waiting, "Trains.jar").length())
  }

  @Test
  fun `a plugin without dependencies leaves everything as it is`() {
    server.install("Chat")
    develops()

    firstStart("Chat")

    assertNobodyWaits()
    assertEquals(emptyList<String>(), secondStart("Chat").names)
  }

  @Test
  fun `only the start before the snapshot's sets anything aside`() {
    server.install("Trains")
    develops("Trains")
    firstStart("Trains")

    val dependencies = secondStart()
    dependencies.startBeforePlugin()
    dependencies.setAside(companion)

    assertTrue("Trains.jar" in jars(), "a restored server just stops")
    assertFalse("disable Trains" in SampleLog.events)
  }

  @Test
  fun `what cannot be set aside stays, and is said so`() {
    server.install("Trains")
    develops("Trains")
    File(waiting, "Trains.jar/in the way").mkdirs()

    firstStart("Trains")

    assertTrue("Trains.jar" in jars())
    assertEquals(listOf("Could not set Trains aside"), logged)
    assertNobodyWaits()
    assertEquals(emptyList<String>(), secondStart("Trains").names)
  }

  // ── What goes wrong ─────────────────────────────────────────────────

  @Test
  fun `one whose jar was there after all is left alone`() {
    server.install("Trains")
    develops("Trains")
    firstStart("Trains")
    server.install("Trains")

    assertEquals(emptyList<String>(), secondStart("Trains").names)
  }

  @Test
  fun `one that fails is known, and the others start`() {
    server.install("Maps")
    server.install("Trains", "version: failing\n")
    server.install("Broken")
    develops("Maps", "Trains", "Broken")
    firstStart("Maps", "Trains", "Broken")
    val dependencies = secondStart()
    pluginJar(File(waiting, "Broken.jar"), "Broken", "version: unloadable\n")

    dependencies.startBeforePlugin()

    assertTrue(dependencies.cameUp("Maps"))
    assertFalse(dependencies.cameUp("Trains"))
    assertFalse(dependencies.cameUp("Broken"))
    assertEquals("Trains", dependencies.failedOf(listOf("Maps", "Trains")))
    assertEquals("Broken", dependencies.failedOf(listOf("Maps", "Broken")))
    assertNull(dependencies.failedOf(listOf("Maps", "Missing")))
    assertEquals(
        listOf(HostNotRunning("Broken", "Broken.jar"), HostNotRunning("Trains")),
        dependencies.notRunning(),
    )
    assertEquals(emptyList<String>(), logged, "Paper says so itself")
  }

  @Test
  fun `one that fails is known by every name it goes by`() {
    server.install("OtherVault", "version: failing\nprovides: [Vault]\n")
    develops("vault")
    firstStart("OtherVault")
    val disabled = secondStart().apply { startBeforePlugin() }
    assertEquals("OtherVault", disabled.failedOf(listOf("vault")))

    File(waiting, "OtherVault.jar").delete()
    val missing = secondStart().apply { startBeforePlugin() }
    assertEquals("OtherVault", missing.failedOf(listOf("vault")))
  }

  @Test
  fun `one that started with the server and failed is known, too`() {
    server.install(
        "Early",
        "version: failing\nload: STARTUP\n",
        paperYml = "name: Early\nloader: x\n",
    )
    develops("Early")
    firstStart("Early")

    val dependencies = secondStart("Early").apply { startBeforePlugin() }

    assertEquals("Early", dependencies.failedOf(listOf("Early")))
    assertEquals(listOf(HostNotRunning("Early")), dependencies.notRunning())
    assertFalse("Early" in dependencies.names, "its data is nobody's to start over")
  }

  @Test
  fun `one that the server did not even load is known, too, and one whose turn is yet to come`() {
    server.install("Maps", "depend: [Gone]\n")
    server.install("Trains")
    server.install("Signs", "version: failing\ndepend: [Shop]\n")
    develops("Trains")
    firstStart("Maps", "Trains", "Signs")

    val dependencies = secondStart("Maps")
    dependencies.startBeforeWorld()
    assertNull(dependencies.failedOf(listOf("Trains")), "it is loaded, and enabled later")
    val maps = HostNotRunning("Maps", "Maps.jar")
    assertEquals(listOf(maps), dependencies.notRunning())

    dependencies.startBeforePlugin()
    loadShop()
    dependencies.startAfterPlugin()
    assertEquals(listOf(maps, HostNotRunning("Signs")), dependencies.notRunning())
  }

  @Test
  fun `they are enabled in the order that the server has loaded them in`() {
    server.install("Maps")
    server.install("Trains")
    server.install("Signs", "load: STARTUP\n")
    develops("Maps", "Trains", "Signs")
    firstStart("Maps", "Trains", "Signs")
    val dependencies = secondStart()
    server.orderOf = { jars -> jars.sortedByDescending { it.name } }

    dependencies.startBeforePlugin()

    val enabled = SampleLog.events.filter { it.startsWith("enable") }.map { it.split(' ')[1] }
    assertEquals(listOf("Signs", "Trains", "Maps"), enabled)
  }

  @Test
  fun `a jar that is gone, or a list that cannot be read, stops nobody`() {
    server.install("Trains")
    develops("Trains")
    firstStart("Trains")
    File(waiting, "Trains.jar").delete()

    val dependencies = secondStart()
    dependencies.startBeforePlugin()
    assertEquals("Trains", dependencies.failedOf(listOf("Trains")))

    File(waiting, "plugins.json").writeText("{ not a list")
    assertEquals(emptyList<String>(), secondStart().names)
    assertEquals(
        listOf("Could not load Trains", "Cannot tell which plugins were set aside"),
        logged,
    )
  }

  @Test
  fun `plugins are to come to a server that has none, one of a project, and one where some wait`() {
    server.install("Companion")
    server.start("Companion")
    assertTrue(dependencies().also { it.serverStarted(companion) }.areToCome)

    nextServer()
    server.install("Maps")
    listAsWaiting(waiting, "Trains")
    server.start("Maps", "Companion")
    assertTrue(dependencies().also { it.serverStarted(companion) }.areToCome)
    File(waiting, "plugins.json").delete()

    nextServer()
    server.install("Maps")
    develops("Trains")
    server.start("Maps", "Companion")
    assertTrue(dependencies().also { it.serverStarted(companion) }.areToCome)
  }

  // ── Native ──────────────────────────────────────────────────────────

  @Test
  fun `natively nobody waits, and the data of all is kept`() {
    trainsAndTheirs()
    File(waiting, "project.json").delete()
    server.install("Trains", "version: failing\ndepend: [Core]\n")
    server.start(*everything, "Companion")
    val dependencies = dependencies()

    dependencies.serverStarted(companion)

    assertEquals(everything.toSet(), dependencies.names.toSet())
    assertTrue(dependencies.haveStarted)
    assertFalse(dependencies.areToCome)
    assertTrue(dependencies.cameUp("Coasters"))
    assertFalse(dependencies.cameUp("Trains"))
    assertEquals(listOf(HostNotRunning("Trains")), dependencies.notRunning())
    assertEquals(dependencies.names.reversed(), dependencies.stopOrder("Maps"))
    dependencies.setAside(companion)
    assertNobodyWaits()
  }

  // ── Around the plugin and the world ─────────────────────────────────

  @Test
  fun `one with an early start runs before the dev world is there, and hears of the others`() {
    server.install("Core", "load: STARTUP\n")
    server.install("Trains", "depend: [Core]\n")
    develops("Trains")
    firstStart("Core", "Trains")
    val dependencies = secondStart()
    data("Core", "its own")
    val void = server.createWorld(WorldCreator("void"))!!

    dependencies.startBeforeWorld()

    assertTrue(dependencies.haveStarted)
    assertEquals(
        listOf(
            "load Core with its own",
            "load Trains with nothing",
            "enable Core with its own",
            "Core hears WorldInitEvent of ${void.name}",
            "Core hears WorldLoadEvent of ${void.name}",
        ),
        SampleLog.events,
    )
    SampleLog.events.clear()
    dependencies.startBeforePlugin()
    assertEquals(listOf("enable Trains with nothing"), SampleLog.events)
  }

  @Test
  fun `what builds on the plugin starts after it, also where Paper has refused it before`() {
    server.install("Trains")
    server.install("Addon", "depend: [Shop]\n")
    server.install("Signs", "softdepend: [market]\n")
    server.install("SignsExtra", "load: STARTUP\nsoftdepend: [Signs, Trains]\n")
    server.install("Both", "softdepend: [Shop]\n")
    server.install("Chat")
    develops("Trains", "Both")
    val all = arrayOf("Addon", "Both", "Chat", "Signs", "SignsExtra", "Trains")

    firstStart(*all)
    assertEquals(listOf("Chat.jar", "Companion.jar"), jars())
    val dependencies = secondStart(*all)
    data("Addon", "what it had")
    dependencies.startBeforePlugin()

    assertEquals(
        setOf("Both", "Trains"),
        dependencies.names.filter(dependencies::cameUp).toSet(),
        "in a circle, what the plugin builds on goes first",
    )
    loadShop()
    SampleLog.events.clear()
    dependencies.startAfterPlugin()
    dependencies.startAfterPlugin()
    assertEquals(
        listOf(
            "load Addon with what it had",
            "load Signs with nothing",
            "load SignsExtra with nothing",
            "enable Addon with what it had",
            "enable Signs with nothing",
            "enable SignsExtra with nothing",
        ),
        SampleLog.events,
    )
    assertEquals(
        listOf("SignsExtra", "Signs", "Addon", "Shop", "Trains", "Both"),
        dependencies.stopOrder("Shop"),
    )
    assertEquals(emptyList<String>(), logged)
  }

  @Test
  fun `one that the plugin asks to come before starts after it`() {
    server.install("Signs")
    develops(loadbefore = listOf("Signs"))
    firstStart("Signs")

    val dependencies = secondStart("Signs")
    dependencies.startBeforePlugin()

    assertEquals(listOf("Signs"), dependencies.names)
    assertFalse(dependencies.cameUp("Signs"))
  }

  @Test
  fun `a Paper plugin that is Bukkit's as well waits, and is that then`() {
    val bukkit = "api-version: '1.21'\nload: STARTUP\n"
    val main = SamplePlugin::class.java.name
    val paper = "name: Core\nmain: $main\nload: STARTUP\ndependencies: { server: { Lib: {} } }\n"
    server.install("Core", bukkit, paperYml = paper)
    server.install("Lib")
    develops("Core")
    firstStart("Lib", "Core")

    val dependencies = secondStart()
    assertEquals(listOf("Lib", "Core"), dependencies.names)
    dependencies.startBeforeWorld()

    assertTrue(dependencies.cameUp("Core"))
    val jar = File(server.pluginsFolder, "Core.jar")
    assertEquals(false, JarDescriptor.read(jar)?.isPaperPlugin, "Paper would refuse it")
  }

  @Test
  fun `one that builds on the plugin hears of the worlds late, if it asked for an early start`() {
    server.install("Gen", "load: STARTUP\nsoftdepend: [Shop]\n")
    server.install("Guide", "softdepend: [Shop]\n")
    develops()
    firstStart("Gen", "Guide")
    val dependencies = secondStart()
    server.createWorld(WorldCreator("dev"))
    dependencies.startBeforePlugin()
    loadShop()
    SampleLog.events.clear()

    dependencies.startAfterPlugin()

    assertEquals(
        listOf("Gen hears WorldInitEvent of dev", "Gen hears WorldLoadEvent of dev"),
        SampleLog.events.filter { "hears World" in it },
    )
  }

  // ── Jars that are not as they should be ─────────────────────────────

  @Test
  fun `a jar that nobody can read keeps no other from waiting`() {
    server.install("Trains")
    pluginJar(File(server.pluginsFolder, "Broken.jar"), "Broken", "commands: [: }")
    File(server.pluginsFolder, "Garbage.jar").writeText("no zip")
    develops("Trains", "Broken")

    firstStart("Trains")

    assertEquals(listOf("Trains"), secondStart().names)
  }

  @Test
  fun `one that Paper refuses does not keep the others from starting`() {
    server.install("Trains")
    server.install("Vault")
    develops("Trains", "Vault")
    firstStart("Trains", "Vault")
    File(waiting, "Trains.jar").writeText("no zip")

    val dependencies = secondStart()
    dependencies.startBeforePlugin()

    assertEquals("Trains", dependencies.failedOf(listOf("Trains")))
    assertTrue(dependencies.cameUp("Vault"))
  }

  @Test
  fun `of two jars with one plugin, neither stays behind for the server to find`() {
    server.install("Trains")
    val twin = File(server.pluginsFolder, "Trains-old.jar")
    File(server.pluginsFolder, "Trains.jar").copyTo(twin)
    develops("Trains")

    firstStart("Trains")

    assertEquals(listOf("Companion.jar"), jars())
    assertEquals(listOf("Trains.jar"), jars(waiting))
  }

  // ── The server has loaded ───────────────────────────────────────────

  @Test
  fun `who comes late hears that the server has loaded, and nobody twice`() {
    server.install("Chat")
    server.install("Deaf", "version: deaf\n")
    server.install("Trains")
    develops("Deaf", "Trains")
    server.install("Shop")
    firstStart("Chat", "Deaf", "Trains")
    val dependencies = secondStart("Chat", "Shop")
    dependencies.startBeforePlugin()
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
