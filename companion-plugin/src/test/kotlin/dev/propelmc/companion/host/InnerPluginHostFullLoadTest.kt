@file:Suppress("DEPRECATION") // Bukkit deprecates plugin.yml's own types; they are under test

package dev.propelmc.companion.host

import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import java.util.logging.Logger
import org.bukkit.Server
import org.bukkit.command.PluginCommand
import org.bukkit.command.SimpleCommandMap
import org.bukkit.plugin.PluginManager
import org.bukkit.plugin.SimplePluginManager
import org.bukkit.plugin.java.JavaPlugin
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.mockbukkit.mockbukkit.MockBukkit
import org.mockbukkit.mockbukkit.ServerMock

/**
 * Drives [InnerPluginHost]'s whole load pipeline with a real `JavaPlugin` subclass packaged into a
 * jar: [TestInnerPlugin] plus a fabricated `plugin.yml`, loaded through `DevPluginClassLoader`,
 * whose `ConfiguredPluginClassLoader` implementation makes the real, unpatched `JavaPlugin`
 * constructor initialize the instance.
 */
class InnerPluginHostFullLoadTest {

  @TempDir lateinit var tempDir: File

  private lateinit var server: ServerMock
  private lateinit var spm: SimplePluginManager
  private lateinit var paperManager: MinimalEnableManager
  private lateinit var fakeServer: Server
  private lateinit var host: InnerPluginHost

  @BeforeEach
  fun setUp() {
    server = MockBukkit.mock()
    spm = SimplePluginManager(server, SimpleCommandMap(server, mutableMapOf()))
    // Modern Paper's SPM delegates enablePlugin/disablePlugin to a separate manager. Plant a tiny
    // manager that does the minimum work — call setEnabled — so our test path doesn't NPE.
    paperManager = MinimalEnableManager(server.pluginManager)
    val pmField = SimplePluginManager::class.java.getDeclaredField("paperPluginManager")
    pmField.isAccessible = true
    pmField.set(spm, paperManager)

    fakeServer = FakeServerWithSpm(server, spm)
    val probe = ReflectionProbe.probe(fakeServer)
    host =
        InnerPluginHost(
            fakeServer,
            javaClass.classLoader,
            probe,
            Logger.getLogger("InnerPluginHostFullLoadTest"),
        )
    TestInnerPluginCounters.reset()
  }

  @AfterEach
  fun tearDown() {
    try {
      host.shutdown()
    } catch (
        @Suppress("TooGenericExceptionCaught") // Test cleanup must not mask test failures
        _: Exception) {}
    MockBukkit.unmock()
  }

  // ── Full load: instance + onEnable + lookupNames write ──────────────

  @Test
  fun `handleRequest loads plugin runs onEnable and registers in lookupNames`() {
    val request = makeLoadRequest("FullLoadOne")
    val result = host.handleRequest(request)

    assertTrue(result is HostLoadResult.Ok, "load failed: $result")
    assertEquals("FullLoadOne", (result as HostLoadResult.Ok).pluginName)

    val inner = host.current()
    assertNotNull(inner)
    assertEquals("FullLoadOne", inner!!.description.name)

    // Inner classloader must be a DevPluginClassLoader (not the system classloader).
    assertTrue(
        inner.javaClass.classLoader.javaClass.simpleName.contains("DevPluginClassLoader"),
        "Inner plugin must be loaded by DevPluginClassLoader, was: ${inner.javaClass.classLoader.javaClass.name}",
    )

    // onEnable ran (plugin is enabled).
    assertTrue(inner.isEnabled, "pluginManager.enablePlugin must have been called")
    assertEquals(
        1,
        TestInnerPluginCounters.enableCount.get(),
        "onEnable must have been called once",
    )

    // getPlugin must return the inner.
    @Suppress("UNCHECKED_CAST") val lookup = readLookupNames()
    assertSame(
        inner,
        lookup["fullloadone"],
        "lookupNames must contain inner under lowercase name",
    )

    // The Paper-side map is the one getPlugin(name) actually reads on real Paper — it must have
    // been written too, and getPlugin must resolve through it end-to-end.
    assertSame(
        inner,
        paperManager.lookupNames["fullloadone"],
        "Paper manager's own lookupNames must contain the inner plugin",
    )
    assertSame(
        inner,
        fakeServer.pluginManager.getPlugin("FullLoadOne"),
        "cross-plugin getPlugin(name) must resolve the inner plugin",
    )
  }

  @Test
  fun `the plugin's commands permissions and help topics are registered`() {
    val result =
        host.handleRequest(
            makeLoadRequest(
                "Registers",
                extraYml = "commands:\n  fly:\npermissions:\n  registers.fly:\n    default: op\n",
            )
        )

    assertTrue(result is HostLoadResult.Ok, "load failed: $result")
    assertSame(
        host.current(),
        fakeServer.commandMap.getCommand("fly").let { it as PluginCommand }.plugin,
    )
    assertNotNull(spm.getPermission("registers.fly"))
    assertNotNull(server.helpMap.getHelpTopic("/fly"))
  }

  @Test
  fun `build directories are loaded instead of the jar when the request names them`() {
    val classes = File(tempDir, "classes")
    val target = File(classes, TestInnerPlugin::class.java.name.replace('.', '/') + ".class")
    target.parentFile.mkdirs()
    target.writeBytes(readClassBytes(TestInnerPlugin::class.java))
    val resources = File(tempDir, "resources").apply { mkdirs() }
    File(resources, "plugin.yml")
        .writeText("name: FromDirs\nmain: ${TestInnerPlugin::class.java.name}\nversion: 1.0\n")

    val result =
        host.handleRequest(
            HostLoadRequest(
                requestId = "dirs",
                jarPath = File(tempDir, "not-built.jar").path,
                pluginName = "FromDirs",
                classesDirs = listOf(classes.path),
                resourcesDir = resources.path,
            )
        )

    assertTrue(result is HostLoadResult.Ok, "load failed: $result")
    val source = host.current()!!.javaClass.protectionDomain.codeSource.location
    assertEquals(classes.toURI().toURL(), source)
  }

  // ── Shutdown ────────────────────────────────────────────────────────

  @Test
  fun `shutdown runs the plugin's onDisable once`() {
    host.handleRequest(makeLoadRequest("ShutdownOne"))
    val inner = host.current()!!

    host.shutdown()
    host.shutdown()

    assertNull(host.current())
    assertFalse(inner.isEnabled, "the plugin must be disabled")
    assertEquals(
        1,
        TestInnerPluginCounters.disableCount.get(),
        "onDisable saves the plugin's state",
    )
  }

  // ── One load per server ─────────────────────────────────────────────

  @Test
  fun `a second load is refused and leaves the first plugin running`() {
    host.handleRequest(makeLoadRequest("First"))
    val first = host.current()!!

    val second = host.handleRequest(makeLoadRequest("Second"))

    val message = (second as HostLoadResult.Failed).message
    assertTrue(message.contains("'First' already ran"), message)
    assertSame(first, host.current())
    assertTrue(first.isEnabled)
    assertEquals(1, TestInnerPluginCounters.enableCount.get())
  }

  @Test
  fun `a load is refused after a build whose code already ran and failed`() {
    host.handleRequest(makeLoadRequest("Exploded", main = TestExplodingPlugin::class.java))

    val second = host.handleRequest(makeLoadRequest("Fixed"))

    assertTrue((second as HostLoadResult.Failed).message.contains("'Exploded' already ran"))
    assertEquals(0, TestInnerPluginCounters.enableCount.get())
  }

  @Test
  fun `a request refused before any plugin code ran leaves the server usable`() {
    val missingDependency = makeLoadRequest("Needy", extraYml = "depend: [Absent]\n")
    assertTrue(host.handleRequest(missingDependency) is HostLoadResult.Failed)

    val corrected = host.handleRequest(makeLoadRequest("Needy"))

    assertTrue(corrected is HostLoadResult.Ok, "nothing ran, so this must load: $corrected")
  }

  // ── Failures are results ────────────────────────────────────────────

  @Test
  fun `a constructor that throws reports the plugin's own exception`() {
    val result = host.handleRequest(makeLoadRequest("Boom", main = TestExplodingPlugin::class.java))

    val message = (result as HostLoadResult.Failed).message
    assertEquals("IllegalStateException: boom in inner plugin constructor", message)
    assertNull(host.current())
  }

  @Test
  fun `a missing library is reported, not thrown`() {
    val result = host.handleRequest(makeLoadRequest("Link", main = TestBadLinkPlugin::class.java))

    val message = (result as HostLoadResult.Failed).message
    assertTrue(message.contains("com/example/MissingLibrary"), message)
  }

  @Test
  fun `a plugin that does not enable is a failed load`() {
    val result =
        host.handleRequest(makeLoadRequest("Unenabled", main = TestFailingEnablePlugin::class.java))

    val message = (result as HostLoadResult.Failed).message
    assertTrue(message.contains("did not enable"), message)
    assertNull(host.current(), "a disabled plugin must not be a patch target")
  }

  @Test
  fun `a main class that is not a plugin is named`() {
    val result = host.handleRequest(makeLoadRequest("Impostor", main = TestNotAPlugin::class.java))

    val message = (result as HostLoadResult.Failed).message
    assertTrue(message.contains("TestNotAPlugin' does not extend JavaPlugin"), message)
  }

  @Test
  fun `a plugin_yml naming a missing main class fails cleanly instead of crashing`() {
    // A typo'd or renamed main class. loadClass misses in our URLs, in the parent, and across every
    // other plugin's loader — that search must terminate in a readable ClassNotFoundException, not
    // a StackOverflowError.
    val result = host.handleRequest(brokenMainRequest("MissingMain"))

    val message = (result as HostLoadResult.Failed).message
    assertTrue(message.contains("NoSuchInnerPlugin"), message)
    assertNull(host.current())
  }

  // ── Brigadier lifecycle-command orchestration ───────────────────────

  private inner class FireRecordingHost :
      InnerPluginHost(
          fakeServer,
          javaClass.classLoader,
          ReflectionProbe.probe(fakeServer),
          Logger.getLogger("FireRecordingHost"),
      ) {
    /** How many onEnables had run at each fire. */
    val fires = mutableListOf<Int>()

    override fun fireLifecycleCommandCollection() {
      fires += TestInnerPluginCounters.enableCount.get()
    }
  }

  @Test
  fun `lifecycle commands are collected once, after onEnable registered their handlers`() {
    val recordingHost = FireRecordingHost()
    recordingHost.handleRequest(makeLoadRequest("FireOrder"))
    assertEquals(listOf(1), recordingHost.fires)

    recordingHost.shutdown()
    assertEquals(listOf(1), recordingHost.fires, "shutdown must not collect again")
  }

  @Test
  fun `lifecycle commands are not collected for a load that failed`() {
    val recordingHost = FireRecordingHost()
    val result = recordingHost.handleRequest(brokenMainRequest("NoFire"))

    assertTrue(result is HostLoadResult.Failed, "precondition: the load must fail")
    assertEquals(emptyList<Int>(), recordingHost.fires)
  }

  // ── helpers ─────────────────────────────────────────────────────────

  /**
   * Builds a JAR containing [TestInnerPlugin]'s compiled `.class` plus a `plugin.yml` that names it
   * as the main class. The JAR lands in [tempDir] so cleanup is automatic.
   */
  private fun makeLoadRequest(
      pluginName: String,
      extraYml: String = "",
      main: Class<*> = TestInnerPlugin::class.java,
  ): HostLoadRequest {
    val jar = File(tempDir, "$pluginName.jar")
    JarOutputStream(jar.outputStream()).use { jos ->
      // Under its actual binary name: DevPluginClassLoader is child-first, so it loads the class
      // from this JAR before falling back to the parent classloader.
      jos.putNextEntry(JarEntry(main.name.replace('.', '/') + ".class"))
      jos.write(readClassBytes(main))
      jos.closeEntry()
      jos.putNextEntry(JarEntry("plugin.yml"))
      jos.write("name: $pluginName\nmain: ${main.name}\nversion: 1.0\n$extraYml".toByteArray())
      jos.closeEntry()
    }
    return HostLoadRequest("r-$pluginName", jar.absolutePath, pluginName)
  }

  /**
   * Builds a JAR with a valid `plugin.yml` naming a main class that is NOT in the JAR, so the
   * description is valid but `loadClass` misses everywhere — the class-not-found path through the
   * cross-plugin fallback.
   */
  private fun brokenMainRequest(pluginName: String): HostLoadRequest {
    val jar = File(tempDir, "$pluginName-broken.jar")
    JarOutputStream(jar.outputStream()).use { jos ->
      jos.putNextEntry(JarEntry("plugin.yml"))
      jos.write(
          """
          name: $pluginName
          main: dev.propelmc.companion.host.NoSuchInnerPlugin
          version: 1.0
          """
              .trimIndent()
              .toByteArray(),
      )
      jos.closeEntry()
    }
    return HostLoadRequest(
        requestId = "$pluginName-broken-${System.nanoTime()}",
        jarPath = jar.absolutePath,
        pluginName = pluginName,
    )
  }

  private fun readClassBytes(cls: Class<*>): ByteArray {
    val resourceName = cls.name.replace('.', '/') + ".class"
    return cls.classLoader.getResourceAsStream(resourceName)!!.use { it.readAllBytes() }
  }

  @Suppress("UNCHECKED_CAST")
  private fun readLookupNames(): Map<String, org.bukkit.plugin.Plugin> {
    val field = SimplePluginManager::class.java.getDeclaredField("lookupNames")
    field.isAccessible = true
    return field.get(spm) as Map<String, org.bukkit.plugin.Plugin>
  }

  private class FakeServerWithSpm(
      private val delegate: Server,
      private val spm: SimplePluginManager,
  ) : Server by delegate {
    override fun getPluginManager(): PluginManager = spm
  }

  /**
   * Tiny stand-in for Paper's modern plugin manager. SPM delegates `enablePlugin`/`disablePlugin`
   * to whatever lives in `paperPluginManager`. We satisfy that contract by calling
   * `JavaPlugin.setEnabled` directly — that's what real Paper does under the hood, minus the
   * datapack/event plumbing we don't need here.
   *
   * Like real Paper's `PaperPluginInstanceManager`, it keeps its OWN `lookupNames` map and resolves
   * `getPlugin(name)` from it — NOT from SPM's map. This models the empirically-verified 1.21.11
   * behavior that the host's dual-write exists for: an SPM-only registration must make these tests
   * fail the cross-plugin lookup, exactly as it does on a real server.
   */
  private class MinimalEnableManager(mock: PluginManager) : PluginManager by mock {
    /** Resolved by the probe via generic signature — same shape as Paper's instance manager. */
    val lookupNames: MutableMap<String, org.bukkit.plugin.Plugin> = HashMap()

    // JavaPlugin.setEnabled internally calls onEnable / onDisable on transition. We only need to
    // flip the flag — Paper's manager would also fire PluginEnable/DisableEvent, but the host
    // tests don't observe events.
    override fun enablePlugin(plugin: org.bukkit.plugin.Plugin) {
      if (plugin !is JavaPlugin || plugin.isEnabled) return
      try {
        plugin.isEnabled = true
      } catch (_: IllegalStateException) {
        plugin.isEnabled = false // As Paper does: log, and leave the plugin disabled.
      }
    }

    override fun disablePlugin(plugin: org.bukkit.plugin.Plugin) {
      if (plugin is JavaPlugin && plugin.isEnabled) plugin.isEnabled = false
    }

    override fun getPlugin(name: String): org.bukkit.plugin.Plugin? = lookupNames[name.lowercase()]

    /**
     * Resolve from our own map, exactly like Paper's instance manager does. This override is load-
     * bearing, not a convenience: `SimplePluginManager.getPlugins()` delegates to whatever sits in
     * `paperPluginManager` — which is this object — so inheriting the `by spm` delegation would
     * bounce the two off each other until the stack overflows.
     */
    override fun getPlugins(): Array<org.bukkit.plugin.Plugin> = lookupNames.values.toTypedArray()
  }
}

/**
 * Cross-classloader counter. Lives in its own file (loaded only by the system classloader) so the
 * JAR-bundled [TestInnerPlugin] (loaded by `DevPluginClassLoader`) and the test (loaded by the
 * system classloader) see the SAME counters. If we put the counters on `TestInnerPlugin`'s
 * companion, each classloader would see its own copy and onEnable bumps would be invisible.
 */
object TestInnerPluginCounters {
  val enableCount: AtomicInteger = AtomicInteger(0)
  val disableCount: AtomicInteger = AtomicInteger(0)

  fun reset() {
    enableCount.set(0)
    disableCount.set(0)
  }
}

/**
 * The fixture plugin loaded into the host. References [TestInnerPluginCounters] (NOT bundled in our
 * JAR), which the child classloader resolves through its parent — keeping the counter shared across
 * both loads of TestInnerPlugin (the system one in test classpath, and the one loaded by
 * DevPluginClassLoader from the JAR).
 */
class TestInnerPlugin : JavaPlugin() {
  override fun onEnable() {
    TestInnerPluginCounters.enableCount.incrementAndGet()
  }

  override fun onDisable() {
    TestInnerPluginCounters.disableCount.incrementAndGet()
  }
}

/**
 * A fixture whose constructor throws after the `JavaPlugin` super-ctor has run — models an edited
 * main class that compiles and loads but blows up on instantiation.
 */
class TestExplodingPlugin : JavaPlugin() {
  init {
    error("boom in inner plugin constructor")
  }
}

/** A fixture whose `onEnable` throws, which a plugin manager logs instead of rethrowing. */
class TestFailingEnablePlugin : JavaPlugin() {
  override fun onEnable() {
    error("boom in onEnable")
  }
}

/** A fixture main class that is not a plugin at all. */
class TestNotAPlugin

/** A fixture missing a library at runtime, which surfaces as an [Error], not an exception. */
class TestBadLinkPlugin : JavaPlugin() {
  init {
    throw NoClassDefFoundError("com/example/MissingLibrary")
  }
}
