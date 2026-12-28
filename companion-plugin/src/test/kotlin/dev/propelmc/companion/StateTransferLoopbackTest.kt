@file:Suppress("DEPRECATION") // Bukkit deprecates its own plugin manager, which the probe needs

package dev.propelmc.companion

import dev.propelmc.cli.config.DevWorld
import dev.propelmc.cli.config.LateStart as CliLateStart
import dev.propelmc.cli.ipc.CompanionClient
import dev.propelmc.cli.ipc.CompanionEndpoint
import dev.propelmc.cli.ipc.InstallPluginsRequest
import dev.propelmc.cli.ipc.LoadRequest
import dev.propelmc.cli.ipc.LoadWaitResult
import dev.propelmc.cli.ipc.PullDeltaRequest
import dev.propelmc.cli.ipc.PushFilesRequest
import dev.propelmc.cli.ipc.TransferResult
import dev.propelmc.cli.ipc.WaitingPlugin as CliWaitingPlugin
import dev.propelmc.cli.ipc.WorldOpStatus
import dev.propelmc.cli.ipc.WorldWaitResult
import dev.propelmc.cli.sync.BundleWriter
import dev.propelmc.cli.sync.StateSync
import dev.propelmc.cli.world.AppliedDelta
import dev.propelmc.cli.world.DevWorldStore
import dev.propelmc.cli.world.SyncScope
import dev.propelmc.companion.host.Dependencies
import dev.propelmc.companion.host.InnerPluginHost
import dev.propelmc.companion.host.PluginInstaller
import dev.propelmc.companion.host.ReflectionProbe
import dev.propelmc.companion.host.TestInnerPlugin
import dev.propelmc.companion.host.TestInnerPluginCounters
import dev.propelmc.companion.testing.FakeServerWithSpm
import dev.propelmc.companion.testing.MinimalEnableManager
import dev.propelmc.companion.testing.WorldsServerMock
import dev.propelmc.companion.testing.freePort
import dev.propelmc.companion.testing.listAsWaiting
import dev.propelmc.companion.testing.pluginJar
import java.io.DataOutputStream
import java.io.File
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.logging.Logger
import java.util.zip.GZIPOutputStream
import org.bukkit.command.SimpleCommandMap
import org.bukkit.plugin.SimplePluginManager
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.mockbukkit.mockbukkit.MockBukkit
import org.mockbukkit.mockbukkit.entity.OfflinePlayerMock

/**
 * The CLI's real client and store against the companion's real server and handlers, over TCP. The
 * modules mirror each other without sharing code, so this is what shows that they understand each
 * other. Only Paper itself is a mock, with a thread of its own as the main one.
 */
class StateTransferLoopbackTest {

  @TempDir lateinit var temp: File
  private val root
    get() = File(temp, "server")

  private val state
    get() = File(temp, ".propel")

  private val scope = SyncScope("dev", "Sample")
  private val alice = UUID(1, 1)
  private val store by lazy { DevWorldStore(state.toPath()) }

  private lateinit var session: Session
  private val client
    get() = session.client

  private val sync
    get() = session.sync

  @BeforeEach
  fun setUp() {
    TestInnerPluginCounters.reset()
    session = Session()
  }

  @AfterEach fun tearDown() = session.close()

  /** One server, from its start to its end, and the CLI's connection to it. */
  private inner class Session : AutoCloseable {
    private val main = Executors.newSingleThreadExecutor()
    private val background = Executors.newSingleThreadExecutor()
    private val threads =
        WorldSyncHandler.Threads(
            main = { task -> main.execute(task) },
            background = { task -> background.execute(task) },
        )
    private val socket = main.submit(Callable(::start)).get()
    private val port = socket.start()
    val client = CompanionClient({ CompanionEndpoint("127.0.0.1", port, TOKEN) })
    val sync = StateSync(store, client, timeoutMs = 10_000)

    init {
      assertSame(CompanionClient.ConnectOutcome.Connected, client.connect(5_000))
    }

    private fun start(): CompanionSocketServer {
      root.mkdirs()
      val server = MockBukkit.mock(WorldsServerMock(root))
      server.addDefaultWorld()
      server.playerList.addOfflinePlayer(OfflinePlayerMock(alice, "Alice"))
      val logger = Logger.getLogger("loopback").apply { useParentHandlers = false }
      val spm = SimplePluginManager(server, SimpleCommandMap(server, mutableMapOf()))
      MinimalEnableManager.plantIn(spm, server.pluginManager)
      val paper = FakeServerWithSpm(server, spm)
      val dependencies = Dependencies(paper, logger, File(root, ".propel-dev/waiting"))
      dependencies.serverStarted(MockBukkit.createMockPlugin("Companion"))
      lateinit var handler: CompanionMessageHandler
      lateinit var files: WorldSyncHandler
      lateinit var installer: PluginInstaller
      val socket =
          CompanionSocketServer(
              logger,
              tokenProvider = { TOKEN },
              CompanionMessages(
                  onLoad = { main.execute { handler.handleLoadRequest(it) } },
                  onWorldRefresh = { main.execute { handler.handleWorldRefresh(it) } },
                  onPushFiles = { request, stream -> files.handlePush(request, stream) },
                  onInstallPlugins = { request, stream -> installer.handle(request, stream) },
                  onPullDelta = { main.execute { files.handlePull(it) } },
              ),
              port = freePort(),
              dependencies = { dependencies.names },
          )
      handler =
          CompanionMessageHandler(
              MockBukkit.createMockPlugin("PropelDev"),
              {
                InnerPluginHost(
                    paper,
                    javaClass.classLoader,
                    ReflectionProbe.probe(paper),
                    logger,
                    dependencies,
                )
              },
              socket,
              root,
              beforeWorld = dependencies::startBeforeWorld,
          )
      files =
          WorldSyncHandler(
              server,
              root,
              logger,
              socket,
              threads,
              OtherDimensions(server),
              dependencies,
              UnkeptData(server, dependencies, "Companion"),
          )
      installer = PluginInstaller(paper, root, logger, socket, threads, dependencies)
      return socket
    }

    override fun close() {
      client.close()
      socket.close()
      main.submit { MockBukkit.unmock() }.get()
      main.shutdownNow()
      background.shutdownNow()
    }
  }

  // ── A project and its server ────────────────────────────────────────

  private fun local(path: String, content: ByteArray) =
      File(state, path).apply {
        parentFile.mkdirs()
        writeBytes(content)
      }

  private fun local(path: String, text: String) = local(path, text.toByteArray())

  private fun remote(path: String) = File(root, path)

  private fun <T> ok(result: TransferResult<T>): T {
    assertTrue(result is TransferResult.Ok, "$result")
    return (result as TransferResult.Ok).value
  }

  private val region = ByteArray(300_000) { (it * 7 % 251).toByte() }

  private fun aProject() {
    local("dev-world/dev/level.dat", "level")
    local("dev-world/dev/region/r.0.0.mca", region)
    local("dev-world/dev/region/r.1.0.mca", "gone soon")
    local("dev-world/dev/playerdata/$alice.dat", "here")
    local("dev-world/@plugins/Sample/config.yml", "a: 1")
    local("ops.json", """[{"uuid":"$alice","name":"Alice"}]""")
  }

  private fun refresh() {
    val request = sync.refreshRequest(DevWorld("dev", null, emptyMap()))
    assertTrue(client.sendWorldRefresh(request))
    val answer = client.awaitWorldReport(request.requestId, 5_000)
    assertTrue(answer is WorldWaitResult.Answered, "$answer")
    val report = (answer as WorldWaitResult.Answered).report
    assertEquals(WorldOpStatus.OK, report.status, report.message)
  }

  // ── State ───────────────────────────────────────────────────────────

  @Test
  fun `a project's state goes into the server as it is`() {
    aProject()

    val pushed = ok(sync.push(scope))

    assertEquals(6, pushed.files)
    assertArrayEquals(region, remote("dev/region/r.0.0.mca").readBytes())
    assertEquals("here", remote("_propel_void/playerdata/$alice.dat").readText())
    assertEquals("a: 1", remote("plugins/Sample/config.yml").readText())
    refresh()
  }

  @Test
  fun `a server that goes on is copied as its disk is, and saved later all the same`() {
    aProject()
    ok(sync.push(scope))
    refresh()
    remote("plugins/Sample/config.yml").writeText("a: 2")

    assertTrue(ok(sync.copy(scope)))

    assertEquals("a: 2", File(state, "dev-world/@plugins/Sample/config.yml").readText())
    assertFalse(ok(sync.copy(scope)), "nothing is new")
    remote("plugins/Sample/config.yml").writeText("a: 3")
    ok(sync.pull(scope))
    assertEquals("a: 3", File(state, "dev-world/@plugins/Sample/config.yml").readText())
  }

  @Test
  fun `only what the server has changed comes back`() {
    aProject()
    ok(sync.push(scope))
    refresh()
    val untouched = File(state, "dev-world/dev/region/r.0.0.mca").apply { setLastModified(1_000) }

    remote("dev/region/r.1.0.mca").delete()
    remote("dev/region/r.2.0.mca").writeText("explored")
    remote("_propel_void/playerdata/$alice.dat").writeText("there")
    val pulled = ok(sync.pull(scope))

    // ops.json comes as the server writes it, which is not how it was written here.
    assertEquals(3 to 1, pulled.changes.changed to pulled.changes.deleted)
    assertEquals("explored", File(state, "dev-world/dev/region/r.2.0.mca").readText())
    assertEquals("there", File(state, "dev-world/dev/playerdata/$alice.dat").readText())
    assertFalse(File(state, "dev-world/dev/region/r.1.0.mca").exists())
    assertEquals(1_000, untouched.lastModified(), "an unchanged file is neither sent nor written")
    assertTrue(File(state, "ops.json").readText().contains("Alice"))

    assertEquals(AppliedDelta(0, 0, 0), ok(sync.pull(scope)).changes)
  }

  @Test
  fun `a new project gets the world its server generates`() {
    ok(sync.push(scope))
    refresh()
    remote("dev/level.dat").writeText("generated")

    ok(sync.pull(scope))

    assertEquals("generated", File(state, "dev-world/dev/level.dat").readText())
  }

  @Test
  fun `the next server goes on where this one ended`() {
    aProject()
    ok(sync.push(scope))
    refresh()
    remote("dev/region/r.0.0.mca").appendText("built")
    ok(sync.pull(scope))
    val before = store.manifest(scope)

    session.close()
    root.deleteRecursively()
    session = Session()
    ok(sync.push(scope))
    refresh()

    assertEquals(AppliedDelta(0, 0, 0), ok(sync.pull(scope)).changes)
    assertEquals(before, store.manifest(scope))
  }

  @Test
  fun `the plugins it builds on get their data, and a name that leads elsewhere is none`() {
    session.close()
    listAsWaiting(File(root, ".propel-dev/waiting"), "Trains", "../up", "a/b")
    session = Session()
    assertEquals(listOf("Trains"), client.dependencies)
    aProject()
    local("dev-world/@plugins/Trains/trains.yml", "t")
    local("dev-world/@plugins/Chat/chat.yml", "c")

    val all = scope.copy(dependencies = client.dependencies)
    ok(sync.push(all))

    assertEquals("t", remote("plugins/Trains/trains.yml").readText())
    assertFalse(remote("plugins/Chat").exists())
    remote("plugins/Trains/trains.yml").writeText("it never started")
    assertEquals(0, ok(sync.pull(all)).changes.deleted)
    assertEquals("t", File(state, "dev-world/@plugins/Trains/trains.yml").readText())
  }

  @Test
  fun `a plugin that comes to a running server waits there, and gets its data before it starts`() {
    val jar = pluginJar(File(temp, "trains-1.0.jar"), "Trains").readBytes()
    val request =
        InstallPluginsRequest(
            "i",
            waiting =
                listOf(CliWaitingPlugin("Trains", "trains-1.0.jar", CliLateStart.AFTER_PLUGIN)),
        )

    val installed =
        ok(
            client.installPlugins(request, 10_000) { out ->
              BundleWriter(out).apply {
                file("${InstallPluginsRequest.WAITING}/trains-1.0.jar", jar.inputStream())
                file("${InstallPluginsRequest.FILES}/plugins/Chat/chat.yml", "c".byteInputStream())
                finish()
              }
            }
        )

    assertEquals(emptyList<String>(), installed.loaded)
    assertEquals(listOf("Trains"), client.dependencies)
    assertArrayEquals(jar, remote(".propel-dev/waiting/trains-1.0.jar").readBytes())
    assertEquals("c", remote("plugins/Chat/chat.yml").readText())
    local("dev-world/@plugins/Trains/trains.yml", "t")
    ok(sync.push(scope.copy(dependencies = client.dependencies)))
    assertEquals("t", remote("plugins/Trains/trains.yml").readText())
    val list = remote(".propel-dev/waiting/plugins.json").readText()
    assertTrue(""""start":"after_plugin"""" in list, "both call it the same: $list")
  }

  @Test
  fun `a jar that the companion refuses says why`() {
    val request = InstallPluginsRequest("i", loadNow = listOf("another.jar"))
    val result = client.installPlugins(request, 10_000) { out -> BundleWriter(out).finish() }
    assertEquals(TransferResult.Failed("the jars are not the ones announced"), result)
  }

  // ── The build ───────────────────────────────────────────────────────

  @Test
  fun `a plugin's jar is pushed and loaded`() {
    aProject()
    val jar = pluginJar(File(temp, "sample-1.0.jar"), "Sample", main = TestInnerPlugin::class.java)

    ok(sync.push(scope, build = mapOf("plugin.jar" to jar.toPath())))
    refresh()
    val guestPath = StateSync.guestBuildPath("plugin.jar")
    val here = guestPath.replace("/srv/server", root.path)
    val request = LoadRequest("l", here, "Sample")
    assertTrue(client.sendLoadRequest(request))

    val result = client.awaitReport("l", 10_000)
    assertTrue(result is LoadWaitResult.Ok, "$result")
    assertEquals(1, TestInnerPluginCounters.enableCount.get())
  }

  // ── Refusals ────────────────────────────────────────────────────────

  @Test
  fun `the server takes no file outside of its places, and the connection goes on`() {
    for (path in listOf("../../evil", "/tmp/evil", "eula.txt", "plugins/Other.jar", "C:/evil")) {
      val request = PushFilesRequest("bad", "dev", "Sample")
      val result = client.pushFiles(request, 5_000) { forge(it, path) }

      assertTrue(result is TransferResult.Failed, "$path: $result")
    }
    assertFalse(remote("eula.txt").exists())
    assertFalse(File(temp, "evil").exists())
    ok(sync.push(scope))
  }

  /** A bundle with one file at [path], which the CLI's own writer refuses to write. */
  private fun forge(out: OutputStream, path: String) {
    val entries = DataOutputStream(GZIPOutputStream(out))
    entries.writeByte(1)
    entries.writeUTF(path)
    entries.writeInt(0)
    entries.writeInt(0)
    entries.writeByte(0)
    entries.close()
  }

  @Test
  fun `a refusal says why, and a failed pull leaves the project alone`() {
    aProject()
    local("dev-world/_propel_void/level.dat", "level")
    val result = sync.push(SyncScope("_propel_void", "Sample"))
    assertTrue((result as TransferResult.Failed).message.contains("is loaded"), result.message)

    val before = store.manifest(scope)
    val pull =
        client.pullDelta(PullDeltaRequest("x", "dev", "../up", emptyMap()), 5_000) { _, _ ->
          error("nothing to receive")
        }
    assertTrue((pull as TransferResult.Failed).message.contains("refused the path"), pull.message)
    assertEquals(before, store.manifest(scope))
  }

  private companion object {
    const val TOKEN = "loopback-token"
  }
}
