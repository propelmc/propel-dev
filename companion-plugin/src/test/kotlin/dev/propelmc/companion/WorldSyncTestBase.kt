package dev.propelmc.companion

import dev.propelmc.companion.host.Dependencies
import dev.propelmc.companion.sync.BundleReader
import dev.propelmc.companion.sync.BundleWriter
import dev.propelmc.companion.sync.stampOf
import dev.propelmc.companion.testing.WorldsServerMock
import dev.propelmc.companion.testing.listAsWaiting
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStream
import java.lang.reflect.Proxy
import java.util.UUID
import java.util.logging.Logger
import org.bukkit.WorldCreator
import org.bukkit.event.world.ChunkLoadEvent
import org.bukkit.plugin.PluginDescriptionFile
import org.bukkit.plugin.java.JavaPlugin
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.io.TempDir
import org.mockbukkit.mockbukkit.MockBukkit
import org.mockbukkit.mockbukkit.entity.OfflinePlayerMock

/** A [WorldSyncHandler] in a server of either layout, with the answers it would send. */
internal abstract class WorldSyncTestBase {

  @TempDir lateinit var root: File
  protected lateinit var server: WorldsServerMock
  protected lateinit var others: OtherDimensions
  protected lateinit var sync: WorldSyncHandler
  protected lateinit var dependencies: Dependencies
  protected lateinit var unkept: UnkeptData
  protected val ipc = RecordingIpc()
  protected val alice = UUID(1, 1)
  protected val level
    get() = File(root, WorldsServerMock.VOID)

  protected class RecordingIpc : CompanionIpc by unexpected() {
    val pushed = mutableListOf<HostFilesPushed>()
    val deltas = mutableListOf<HostFilesDelta>()
    var files = emptyMap<String, String>()
    var deleted = emptyList<String>()

    override fun sendFilesPushed(report: HostFilesPushed) {
      pushed += report
    }

    override fun sendFilesDelta(header: HostFilesDelta, bundle: File?) {
      deltas += header
      val contents = linkedMapOf<String, ByteArrayOutputStream>()
      deleted = buildList {
        bundle?.inputStream()?.use { input ->
          BundleReader(input)
              .read(
                  object : BundleReader.Target {
                    override fun open(path: String): OutputStream =
                        ByteArrayOutputStream().also { contents[path] = it }

                    override fun deleted(path: String) {
                      add(path)
                    }
                  }
              )
        }
      }
      files = contents.mapValues { it.value.toString(Charsets.UTF_8) }
    }
  }

  @BeforeEach fun setUp() = start(modern = false)

  protected fun start(modern: Boolean) {
    if (MockBukkit.isMocked()) MockBukkit.unmock()
    server = MockBukkit.mock(WorldsServerMock(root, modern))
    server.addDefaultWorld()
    server.playerList.addOfflinePlayer(OfflinePlayerMock(alice, "Alice"))
    others = OtherDimensions(server)
    val now = { task: () -> Unit -> task() }
    dependencies =
        Dependencies(
            server,
            Logger.getLogger("sync").apply { useParentHandlers = false },
            file(".propel-dev/waiting"),
        )
    sync =
        WorldSyncHandler(
            server,
            root,
            Logger.getLogger("sync").apply { useParentHandlers = false },
            ipc,
            WorldSyncHandler.Threads(main = now, background = now),
            others,
            dependencies,
            UnkeptData(server, dependencies, "Companion").also { unkept = it },
        )
  }

  /** As a server restored from a snapshot has them: [names] are set aside and not started. */
  protected fun dependenciesWait(vararg names: String) {
    listAsWaiting(file(".propel-dev/waiting"), *names)
    dependencies.serverStarted(MockBukkit.createMockPlugin("Companion"))
  }

  /** As in native mode, where [plugins] run from the start. */
  protected fun dependenciesRun(vararg plugins: JavaPlugin) {
    val yml = "name: Companion\nmain: x\nversion: 1\n"
    val description = PluginDescriptionFile(yml.reader())
    dependencies.serverStarted(MockBukkit.loadWith(Busy::class.java, description))
  }

  @AfterEach fun tearDown() = MockBukkit.unmock()

  protected fun file(path: String) = File(root, path)

  protected fun write(path: String, text: String) =
      file(path).apply {
        parentFile.mkdirs()
        writeText(text)
      }

  protected fun bundle(write: BundleWriter.() -> Unit): ByteArray {
    val out = ByteArrayOutputStream()
    BundleWriter(out).apply(write).finish()
    return out.toByteArray()
  }

  protected fun push(vararg files: Pair<String, String>, world: String = "dev"): HostFilesPushed {
    val bundle = bundle { for ((path, text) in files) file(path, text.byteInputStream()) }
    return pushBundle(bundle, world)
  }

  protected fun pushBundle(bundle: ByteArray, world: String = "dev"): HostFilesPushed {
    sync.handlePush(HostPushFilesRequest("p", world, "MyPlugin"), bundle.inputStream())
    val report = ipc.pushed.last()
    assertEquals("p", report.requestId)
    assertEquals(
        emptyList<String>(),
        file(".propel-dev").list().orEmpty().filter { it.startsWith("incoming") },
        "nothing half-unpacked may stay behind",
    )
    return report
  }

  protected fun pull(
      vararg manifest: Pair<String, String>,
      running: Boolean = false,
  ): HostFilesDelta {
    val stamps = manifest.toMap().mapValues { stampOf(it.value.byteInputStream()) }
    sync.handlePull(HostPullDeltaRequest("d", "dev", "MyPlugin", stamps, running))
    val header = ipc.deltas.last()
    assertEquals("d", header.requestId)
    assertEquals(
        emptyList<String>(),
        file(".propel-dev").list().orEmpty().filter { it.startsWith("outgoing") },
        "the spooled delta must be gone once it is sent",
    )
    return header
  }

  protected fun loadDevWorld() {
    server.createWorld(WorldCreator("dev"))
  }

  /** What the server reports when somebody goes through a portal. */
  protected fun visit(world: String) {
    val chunk = server.getWorld(world)!!.getChunkAt(0, 0)
    others.onChunkLoad(ChunkLoadEvent(chunk, false))
  }

  /** A plugin that does something in its `onDisable`. */
  open class Busy : JavaPlugin() {
    var onDisabled: () -> Unit = {}

    override fun onDisable() = onDisabled()
  }

  protected fun busy(name: String, onDisabled: () -> Unit): Busy =
      MockBukkit.loadWith(Busy::class.java, PluginDescriptionFile(name, "1", "x")).also {
        it.onDisabled = onDisabled
      }

  private companion object {
    /** Everything this handler has no business sending. */
    fun unexpected(): CompanionIpc =
        java.lang.reflect.Proxy.newProxyInstance(
            CompanionIpc::class.java.classLoader,
            arrayOf(CompanionIpc::class.java),
        ) { _, method, _ ->
          error("unexpected ${method.name}")
        } as CompanionIpc
  }
}
