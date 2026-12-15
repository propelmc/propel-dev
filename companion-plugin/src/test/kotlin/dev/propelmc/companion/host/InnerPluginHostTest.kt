@file:Suppress("DEPRECATION") // Bukkit deprecates plugin.yml's own types; they are under test

package dev.propelmc.companion.host

import java.io.File
import java.util.logging.Logger
import org.bukkit.Server
import org.bukkit.command.SimpleCommandMap
import org.bukkit.plugin.PluginManager
import org.bukkit.plugin.SimplePluginManager
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.mockbukkit.mockbukkit.MockBukkit
import org.mockbukkit.mockbukkit.ServerMock

/**
 * [InnerPluginHost]'s refusals: the requests it turns down before any plugin code runs. The load
 * pipeline itself is in [InnerPluginHostFullLoadTest].
 */
class InnerPluginHostTest {

  @TempDir lateinit var tempDir: File

  private lateinit var server: ServerMock
  private lateinit var fakeServer: FakeServerWithSpm
  private lateinit var probe: ReflectionProbe
  private lateinit var host: InnerPluginHost

  @BeforeEach
  fun setUp() {
    server = MockBukkit.mock()
    val spm = SimplePluginManager(server, SimpleCommandMap(server, mutableMapOf()))
    fakeServer = FakeServerWithSpm(server, spm)
    probe = ReflectionProbe.probe(fakeServer)
    host =
        InnerPluginHost(
            fakeServer,
            javaClass.classLoader,
            probe,
            Logger.getLogger("InnerPluginHostTest"),
        )
  }

  @AfterEach
  fun tearDown() {
    MockBukkit.unmock()
  }

  // ── before a load ───────────────────────────────────────────────────

  @Test
  fun `shutdown without a load is a no-op`() {
    host.shutdown()
    assertNull(host.current())
  }

  // ── plugin.yml resolution failure ───────────────────────────────────

  @Test
  fun `handleRequest fails cleanly when jar does not exist`() {
    val request =
        HostLoadRequest(
            requestId = "r1",
            jarPath = File(tempDir, "nonexistent.jar").absolutePath,
            pluginName = "MyPlugin",
        )
    val result = host.handleRequest(request)
    assertTrue(result is HostLoadResult.Failed)
    val msg = (result as HostLoadResult.Failed).message
    assertTrue(msg.contains("plugin.yml"), "expected plugin.yml-not-found error, got: $msg")
    assertNull(host.current(), "a failed load must not leave a plugin")
  }

  @Test
  fun `handleRequest fails cleanly when jar has no plugin yml`() {
    val emptyJar = File(tempDir, "empty.jar")
    java.util.jar.JarOutputStream(emptyJar.outputStream()).use { /* empty */ }
    val request =
        HostLoadRequest(requestId = "r1", jarPath = emptyJar.absolutePath, pluginName = "MyPlugin")
    val result = host.handleRequest(request)
    assertTrue(result is HostLoadResult.Failed)
  }

  @Test
  fun `handleRequest explains that paper-plugin-yml jars need native mode`() {
    val paperJar = File(tempDir, "paperplugin.jar")
    java.util.jar.JarOutputStream(paperJar.outputStream()).use { jos ->
      jos.putNextEntry(java.util.jar.JarEntry("paper-plugin.yml"))
      jos.write("name: MyPlugin\nversion: 1.0\nmain: com.example.Main\n".toByteArray())
      jos.closeEntry()
    }
    val request =
        HostLoadRequest(requestId = "r1", jarPath = paperJar.absolutePath, pluginName = "MyPlugin")
    val result = host.handleRequest(request)
    assertTrue(result is HostLoadResult.Failed)
    assertEquals(InnerPluginHost.PAPER_PLUGIN_MESSAGE, (result as HostLoadResult.Failed).message)
  }

  @Test
  fun `handleRequest detects paper-plugin-yml in the resources dir`() {
    val resourcesDir = File(tempDir, "resources").apply { mkdirs() }
    File(resourcesDir, "paper-plugin.yml")
        .writeText("name: MyPlugin\nversion: 1.0\nmain: com.example.Main\n")
    val emptyJar = File(tempDir, "empty.jar")
    java.util.jar.JarOutputStream(emptyJar.outputStream()).use { /* empty */ }
    val request =
        HostLoadRequest(
            requestId = "r1",
            jarPath = emptyJar.absolutePath,
            pluginName = "MyPlugin",
            resourcesDir = resourcesDir.absolutePath,
        )
    val result = host.handleRequest(request)
    assertTrue(result is HostLoadResult.Failed)
    assertEquals(InnerPluginHost.PAPER_PLUGIN_MESSAGE, (result as HostLoadResult.Failed).message)
  }

  @Test
  fun `a plugin yml in the resources dir wins over paper-plugin-yml detection`() {
    // A project mid-migration may have both; plugin.yml means the Bukkit path is viable.
    val resourcesDir = File(tempDir, "resources").apply { mkdirs() }
    File(resourcesDir, "paper-plugin.yml").writeText("name: MyPlugin\nversion: 1.0\n")
    File(resourcesDir, "plugin.yml")
        .writeText("name: MyPlugin\nversion: 1.0\nmain: com.example.Missing\n")
    val emptyJar = File(tempDir, "empty.jar")
    java.util.jar.JarOutputStream(emptyJar.outputStream()).use { /* empty */ }
    val request =
        HostLoadRequest(
            requestId = "r1",
            jarPath = emptyJar.absolutePath,
            pluginName = "MyPlugin",
            resourcesDir = resourcesDir.absolutePath,
        )
    val result = host.handleRequest(request)
    // The load proceeds past description lookup and fails later (main class missing) —
    // the point is it must NOT be rejected as a Paper plugin.
    assertTrue(result is HostLoadResult.Failed)
    assertFalse((result as HostLoadResult.Failed).message.contains("paper-plugin.yml"))
  }

  @Test
  fun `a paper-plugin yml is recognized when the jar is not built`() {
    val resourcesDir = File(tempDir, "resources").apply { mkdirs() }
    File(resourcesDir, "paper-plugin.yml").writeText("name: P\n")
    val result =
        host.handleRequest(
            HostLoadRequest(
                jarPath = File(tempDir, "absent.jar").path,
                resourcesDir = resourcesDir.path,
            )
        )
    assertEquals(InnerPluginHost.PAPER_PLUGIN_MESSAGE, (result as HostLoadResult.Failed).message)
  }

  @Test
  fun `a plugin yml the validator rejects fails with its message`() {
    val resourcesDir = File(tempDir, "resources").apply { mkdirs() }
    File(resourcesDir, "plugin.yml")
        .writeText("name: Early\nversion: 1.0\nmain: com.example.Early\nload: STARTUP\n")
    val result = host.handleRequest(HostLoadRequest(resourcesDir = resourcesDir.path))
    val message = (result as HostLoadResult.Failed).message
    assertTrue(message.contains("--mode native"), message)
  }

  @Test
  fun `an unreadable plugin yml fails instead of throwing`() {
    val resourcesDir = File(tempDir, "resources").apply { mkdirs() }
    File(resourcesDir, "plugin.yml").writeText("version: 1.0\n")
    val result = host.handleRequest(HostLoadRequest(resourcesDir = resourcesDir.path))
    assertTrue(
        (result as HostLoadResult.Failed).message.contains("InvalidDescriptionException"),
        result.message,
    )
  }

  private class FakeServerWithSpm(
      private val delegate: Server,
      private val spm: SimplePluginManager,
  ) : Server by delegate {
    override fun getPluginManager(): PluginManager = spm
  }
}
