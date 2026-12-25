package dev.propelmc.companion.host

import dev.propelmc.companion.testing.JarServer
import dev.propelmc.companion.testing.listAsWaiting
import dev.propelmc.companion.testing.pluginJar
import dev.propelmc.companion.testing.recordingLogger
import io.papermc.paper.SparksFly
import java.io.File
import me.lucko.spark.bukkit.BukkitSparkPlugin
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.mockbukkit.mockbukkit.MockBukkit

/** The spark that a server passes over, as it has its own. [JarServer] does so as Paper does. */
class BundledSparkTest {

  @TempDir lateinit var root: File
  private val waiting
    get() = File(root, ".propel-dev/waiting")

  @AfterEach
  fun tearDown() {
    MockBukkit.unmock()
    SparksFly.isPreferred = false
  }

  private fun spark(directory: File, yml: String = "") =
      pluginJar(File(directory, "spark.jar"), "spark", yml, BukkitSparkPlugin::class.java)

  /** A server that has started with what is in its `plugins`. */
  private fun start(): Dependencies {
    if (MockBukkit.isMocked()) MockBukkit.unmock()
    val server = JarServer(MockBukkit.mock(), root)
    server.install("Companion")
    server.start("spark", "Companion")
    return Dependencies(server, recordingLogger(mutableListOf()), waiting).also {
      it.serverStarted(checkNotNull(server.pluginManager.getPlugin("Companion")))
    }
  }

  @Test
  fun `nobody misses it`() {
    spark(File(root, "plugins").apply { mkdirs() })

    val dependencies = start().apply { startBeforePlugin() }

    assertEquals(emptyList<HostNotRunning>(), dependencies.notRunning())
  }

  @Test
  fun `it waits for nothing where the CLI has it wait, which does not know what a server brings`() {
    listAsWaiting(waiting, "spark")
    spark(waiting)

    val dependencies = start()
    assertEquals(emptyList<String>(), dependencies.names)
    dependencies.startBeforePlugin()
    assertEquals(emptyList<HostNotRunning>(), dependencies.notRunning())
  }

  @Test
  fun `where the plugin is preferred, it is one like any other`() {
    SparksFly.isPreferred = true
    listAsWaiting(waiting, "spark")
    spark(waiting, "version: failing\n")

    val dependencies = start().apply { startBeforePlugin() }

    assertEquals(listOf(HostNotRunning("spark")), dependencies.notRunning())
  }
}
