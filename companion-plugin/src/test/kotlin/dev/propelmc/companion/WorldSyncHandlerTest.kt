package dev.propelmc.companion

import dev.propelmc.companion.host.Dependencies
import dev.propelmc.companion.sync.BundleReader
import dev.propelmc.companion.sync.BundleWriter
import dev.propelmc.companion.sync.FileStamp
import dev.propelmc.companion.sync.stampOf
import dev.propelmc.companion.testing.WorldsServerMock
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStream
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.logging.Logger
import org.bukkit.World
import org.bukkit.WorldCreator
import org.bukkit.event.world.ChunkLoadEvent
import org.bukkit.plugin.PluginDescriptionFile
import org.bukkit.plugin.java.JavaPlugin
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.mockbukkit.mockbukkit.MockBukkit
import org.mockbukkit.mockbukkit.entity.OfflinePlayerMock
import org.mockbukkit.mockbukkit.world.WorldMock

/** [WorldSyncHandler] on both layouts, with the answers it would send. */
class WorldSyncHandlerTest {

  @TempDir lateinit var root: File
  private lateinit var server: WorldsServerMock
  private lateinit var others: OtherDimensions
  private lateinit var sync: WorldSyncHandler
  private lateinit var dependencies: Dependencies
  private val ipc = RecordingIpc()
  private val alice = UUID(1, 1)
  private val level
    get() = File(root, WorldsServerMock.VOID)

  private class RecordingIpc : CompanionIpc by unexpected() {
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

  private fun start(modern: Boolean) {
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
            wait = false,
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
        )
  }

  /** As a server restored from a snapshot has them: [names] are set aside and not started. */
  private fun dependenciesWait(vararg names: String) {
    val list = names.joinToString(",", "[", "]") { """{"name":"$it","jar":"$it.jar"}""" }
    write(".propel-dev/waiting/plugins.json", list)
    dependencies.serverStarted(MockBukkit.createMockPlugin("Companion"))
  }

  /** As in native mode, where [plugins] run from the start. */
  private fun dependenciesRun(vararg plugins: JavaPlugin) {
    val names = plugins.map { it.name }
    val yml = "name: Companion\nmain: x\nversion: 1\nsoftdepend: $names\n"
    val description = PluginDescriptionFile(yml.reader())
    dependencies.serverStarted(MockBukkit.loadWith(Busy::class.java, description))
  }

  @AfterEach fun tearDown() = MockBukkit.unmock()

  private fun file(path: String) = File(root, path)

  private fun write(path: String, text: String) =
      file(path).apply {
        parentFile.mkdirs()
        writeText(text)
      }

  private fun bundle(write: BundleWriter.() -> Unit): ByteArray {
    val out = ByteArrayOutputStream()
    BundleWriter(out).apply(write).finish()
    return out.toByteArray()
  }

  private fun push(vararg files: Pair<String, String>, world: String = "dev"): HostFilesPushed {
    val bundle = bundle { for ((path, text) in files) file(path, text.byteInputStream()) }
    return pushBundle(bundle, world)
  }

  private fun pushBundle(bundle: ByteArray, world: String = "dev"): HostFilesPushed {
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

  private fun pull(vararg manifest: Pair<String, String>): HostFilesDelta {
    val stamps = manifest.toMap().mapValues { stampOf(it.value.byteInputStream()) }
    sync.handlePull(HostPullDeltaRequest("d", "dev", "MyPlugin", stamps))
    val header = ipc.deltas.last()
    assertEquals("d", header.requestId)
    assertEquals(
        emptyList<String>(),
        file(".propel-dev").list().orEmpty().filter { it.startsWith("outgoing") },
        "the spooled delta must be gone once it is sent",
    )
    return header
  }

  private fun loadDevWorld() {
    server.createWorld(WorldCreator("dev"))
  }

  /** What the server reports when somebody goes through a portal. */
  private fun visit(world: String) {
    val chunk = server.getWorld(world)!!.getChunkAt(0, 0)
    others.onChunkLoad(ChunkLoadEvent(chunk, false))
  }

  // ── Push ────────────────────────────────────────────────────────────

  @Test
  fun `puts every kind of file where this server looks for it`() {
    val report =
        push(
            "world/level.dat" to "level",
            "world/region/r.0.0.mca" to "blocks",
            "players/data/$alice.dat" to "position",
            "players/stats/$alice.json" to "{}",
            "plugins/MyPlugin/config.yml" to "a: 1",
            "ops.json" to """[{"uuid":"$alice","name":"Alice"}]""",
            "build/plugin.jar" to "jar",
        )

    assertEquals(HostTransferStatus.OK, report.status, report.message)
    assertEquals(7, report.files)
    assertEquals("level", file("dev/level.dat").readText())
    assertEquals("blocks", file("dev/region/r.0.0.mca").readText())
    assertEquals("position", File(level, "playerdata/$alice.dat").readText())
    assertEquals("{}", File(level, "stats/$alice.json").readText())
    assertEquals("a: 1", file("plugins/MyPlugin/config.yml").readText())
    assertEquals("jar", file(".propel-dev/build/plugin.jar").readText())
    assertEquals(listOf(alice), server.operators.map { it.uniqueId })
  }

  @Test
  fun `puts them where a server from 26 on looks for them`() {
    start(modern = true)

    push("world/region/r.0.0.mca" to "blocks", "players/data/$alice.dat" to "position")

    val dimension = File(level, "dimensions/minecraft/dev")
    assertEquals("blocks", File(dimension, "region/r.0.0.mca").readText())
    assertEquals("position", File(level, "players/data/$alice.dat").readText())
  }

  @Test
  fun `a world of the old layout goes where a server from 26 on imports it`() {
    start(modern = true)
    write("${WorldsServerMock.VOID}/dimensions/minecraft/dev/region/old.mca", "left over")

    push("world/level.dat" to "level")

    assertEquals("level", file("dev/level.dat").readText())
    assertFalse(File(level, "dimensions/minecraft/dev").exists(), "there must be only one `dev`")
  }

  @Test
  fun `a world of 26 is refused by an older server, which would not find it`() {
    val report = push("world/region/r.0.0.mca" to "blocks", "build/a.jar" to "jar")

    assertEquals(HostTransferStatus.FAILED, report.status)
    assertTrue(report.message!!.contains("last played on Minecraft 26 or later"), report.message)
    assertFalse(file(".propel-dev/build").exists(), "a refusal changes nothing")
  }

  @Test
  fun `what comes replaces what was there, and the rest stays`() {
    push("plugins/MyPlugin/old.yml" to "old", "build/old.jar" to "old")
    write("plugins/Other/config.yml", "other")

    val report = push("plugins/MyPlugin/new.yml" to "new")

    assertEquals(1 to 3L, report.files to report.bytes)
    assertEquals(listOf("new.yml"), file("plugins/MyPlugin").list()!!.toList())
    assertTrue(file("plugins/Other/config.yml").exists())
    assertTrue(file(".propel-dev/build/old.jar").exists(), "no build came, so it stays")
  }

  @Test
  fun `players that are not in the push are gone`() {
    write("${WorldsServerMock.VOID}/stats/stranger.json", "{}")

    push("players/data/$alice.dat" to "position")

    assertFalse(File(level, "stats").exists())
  }

  @Test
  fun `a world that is loaded is not replaced under the server`() {
    push("world/level.dat" to "one")
    loadDevWorld()

    val report = push("world/level.dat" to "two")

    assertEquals(HostTransferStatus.FAILED, report.status)
    assertTrue(report.message!!.contains("'dev' is loaded"), report.message)
    assertEquals("one", file("dev/level.dat").readText())
  }

  @ParameterizedTest
  @ValueSource(
      strings =
          [
              "eula.txt",
              "server.jar",
              "world",
              "build",
              "plugins/Other/config.yml",
              "plugins/MyPlugin",
              "players/data",
              "players/secrets/x.dat",
              ".propel-dev/propel-dev-agent.jar",
          ]
  )
  fun `a file with no place here is refused`(path: String) {
    val report = push("build/a.jar" to "jar", path to "x")

    assertEquals(HostTransferStatus.FAILED, report.status)
    assertEquals("no place for \"$path\" in this server", report.message)
    assertFalse(file(".propel-dev/build").exists())
  }

  @Test
  fun `a deletion, broken operators and a cut off bundle fail the push`() {
    val deletion = pushBundle(bundle { deleted("world/level.dat") })
    assertTrue(deletion.message!!.contains("a push deletes nothing"), deletion.message)

    val operators = push("world/level.dat" to "x", "ops.json" to "nope")
    assertTrue(operators.message!!.contains("ops.json"), operators.message)
    assertFalse(file("dev").exists())

    val whole = bundle { file("build/a.jar", ByteArray(5_000) { it.toByte() }.inputStream()) }
    assertEquals(HostTransferStatus.FAILED, pushBundle(whole.copyOf(whole.size / 2)).status)
    assertEquals(HostTransferStatus.FAILED, pushBundle(ByteArray(0)).status)
  }

  @Test
  fun `a world's name cannot lead out of the server`() {
    val report = push("world/level.dat" to "x", world = "../elsewhere")

    assertEquals(HostTransferStatus.FAILED, report.status)
    assertFalse(File(root.parentFile, "elsewhere").exists())
  }

  // ── Pull ────────────────────────────────────────────────────────────

  @Test
  fun `saves, and sends only what has changed`() {
    push("world/level.dat" to "level", "world/region/a.mca" to "a", "world/region/b.mca" to "b")
    loadDevWorld()
    write("dev/region/a.mca", "A")
    write("dev/region/c.mca", "c")
    write("dev/session.lock", "x")
    file("dev/region/b.mca").delete()

    val header =
        pull(
            "world/level.dat" to "level",
            "world/region/a.mca" to "a",
            "world/region/b.mca" to "b",
        )

    assertEquals(HostTransferStatus.OK, header.status, header.message)
    assertEquals(
        mapOf("world/region/a.mca" to "A", "world/region/c.mca" to "c", "ops.json" to "[]\n"),
        ipc.files,
    )
    assertEquals(listOf("world/region/b.mca"), ipc.deleted)
    assertEquals(3 to 1, header.changed to header.deleted)
    assertEquals(listOf("dev"), server.saved)
    assertEquals(1, server.playerSaves)
  }

  @Test
  fun `a manifest that matches everything leaves nothing to send`() {
    push("world/level.dat" to "level", "ops.json" to "[]")
    loadDevWorld()

    val header = pull("world/level.dat" to "level", "ops.json" to "[]\n")

    assertEquals(0 to 0, header.changed to header.deleted)
    assertTrue(ipc.files.isEmpty() && ipc.deleted.isEmpty())
  }

  @Test
  fun `what a server gave once, it goes on giving`() {
    loadDevWorld()
    write("dev/region/a.mca", "a")
    write("dev/region/b.mca", "b")
    pull()
    assertEquals(setOf("world/region/a.mca", "world/region/b.mca", "ops.json"), ipc.files.keys)

    // The CLI has them now, and they never came in a push.
    write("dev/region/a.mca", "A")
    file("dev/region/b.mca").delete()
    pull("world/region/a.mca" to "a", "world/region/b.mca" to "b", "ops.json" to "[]\n")

    assertEquals(mapOf("world/region/a.mca" to "A"), ipc.files)
    assertEquals(listOf("world/region/b.mca"), ipc.deleted)
  }

  @Test
  fun `the import into the new layout comes back as changes`() {
    start(modern = true)
    push("world/level.dat" to "level", "world/region/a.mca" to "a")
    loadDevWorld()

    pull("world/level.dat" to "level", "world/region/a.mca" to "a")

    assertEquals(listOf("world/level.dat"), ipc.deleted)
    assertNull(ipc.files["world/region/a.mca"])
  }

  @Test
  fun `brings the players, the plugin's data and the operators`() {
    write("${WorldsServerMock.VOID}/playerdata/$alice.dat", "position")
    write("${WorldsServerMock.VOID}/advancements/$alice.json", "{}")
    write("plugins/MyPlugin/data/store.db", "rows")
    write("plugins/Other/config.yml", "other")
    server.getOfflinePlayer(alice).isOp = true

    pull()

    assertEquals(
        setOf(
            "players/data/$alice.dat",
            "players/advancements/$alice.json",
            "plugins/MyPlugin/data/store.db",
            "ops.json",
        ),
        ipc.files.keys,
    )
    assertTrue("Alice" in ipc.files.getValue("ops.json"))
  }

  @Test
  fun `a server that never got the state does not report it as deleted`() {
    loadDevWorld()
    write("plugins/MyPlugin/config.yml", "the plugin's defaults")

    val header =
        pull(
            "world/level.dat" to "level",
            "players/data/$alice.dat" to "position",
            "plugins/MyPlugin/config.yml" to "what the developer wrote",
            "ops.json" to "[1]",
        )

    assertEquals(HostTransferStatus.OK, header.status)
    assertTrue(ipc.files.isEmpty(), "${ipc.files}")
    assertTrue(ipc.deleted.isEmpty(), "${ipc.deleted}")
  }

  @Test
  fun `a push that failed counts as none`() {
    push("world/level.dat" to "level", "ops.json" to "broken")
    loadDevWorld()

    pull("world/level.dat" to "level")

    assertTrue(ipc.deleted.isEmpty())
  }

  @Test
  fun `a world that did not load is not reported at all`() {
    push("world/level.dat" to "level", "world/region/a.mca" to "a")

    val header = pull("world/level.dat" to "level", "world/region/a.mca" to "a")

    assertEquals(0, header.deleted)
    assertFalse(ipc.files.keys.any { it.startsWith("world/") })
  }

  @Test
  fun `leaves out links and names that do not work everywhere`() {
    assumeFalse(System.getProperty("os.name").startsWith("Windows"))
    write("plugins/MyPlugin/fine.yml", "fine")
    write("plugins/MyPlugin/a:b.yml", "no")
    write("plugins/MyPlugin/back\\slash.yml", "no")
    val secret = write("secret.txt", "secret")
    Files.createSymbolicLink(file("plugins/MyPlugin/link.txt").toPath(), secret.toPath())
    Files.createSymbolicLink(file("plugins/MyPlugin/dir").toPath(), root.toPath())

    val header = pull()

    assertEquals(setOf("plugins/MyPlugin/fine.yml", "ops.json"), ipc.files.keys)
    assertEquals(
        listOf("a:b.yml", "back\\slash.yml", "dir", "link.txt"),
        header.skipped.map { it.removePrefix("plugins/MyPlugin/") }.sorted(),
    )
  }

  @Test
  fun `a pull that cannot be collected is answered too`() {
    sync.handlePull(HostPullDeltaRequest("d", "dev", "../x", emptyMap<String, FileStamp>()))

    val header = ipc.deltas.single()
    assertEquals(HostTransferStatus.FAILED, header.status)
    assertTrue(header.message!!.contains("refused the path"), header.message)
    assertTrue(ipc.files.isEmpty())
  }

  @Test
  fun `an unreadable directory fails the pull instead of reporting its files deleted`() {
    assumeFalse(System.getProperty("os.name").startsWith("Windows"))
    push("world/level.dat" to "level", "world/region/r.mca" to "data")
    loadDevWorld()
    val region = file("dev/region")
    region.setReadable(false, false)
    try {
      assumeFalse(region.canRead(), "root ignores chmod 000")
      val header = pull("world/level.dat" to "level", "world/region/r.mca" to "data")
      assertEquals(HostTransferStatus.FAILED, header.status, "unreadable dir must fail pull")
      assertTrue(ipc.deleted.isEmpty(), "must never report unreadable files as deleted")
    } finally {
      region.setReadable(true, false)
    }
  }

  @Test
  fun `a temporary file vanishing mid-pull does not fail the pull`() {
    push("world/level.dat" to "level")
    loadDevWorld()
    val pluginDir = file("plugins/MyPlugin").apply { mkdirs() }
    write("plugins/MyPlugin/stable.yml", "ok")
    val stop = java.util.concurrent.atomic.AtomicBoolean(false)
    val churn = Thread {
      var i = 0
      while (!stop.get()) {
        val tmp = File(pluginDir, "journal-${i++}.tmp")
        runCatching {
          tmp.writeText("x".repeat(128))
          tmp.delete()
        }
      }
    }
    churn.start()
    try {
      repeat(50) {
        val header = pull("world/level.dat" to "level")
        assertEquals(
            HostTransferStatus.OK,
            header.status,
            "iteration $it failed: ${header.message}",
        )
      }
    } finally {
      stop.set(true)
      churn.join(2_000)
    }
  }

  @Test
  fun `pushing a world whose modern directory collides with the loaded overworld is refused`() {
    start(modern = true)
    val report = push("world/region/a.mca" to "x", world = "overworld")
    assertEquals(HostTransferStatus.FAILED, report.status)
    assertTrue(report.message!!.contains("loaded"), report.message)
  }

  // ── The nether and the end ──────────────────────────────────────────

  private val nether = "${WorldsServerMock.VOID}_nether"

  @Test
  fun `the nether is sent once somebody was there, and the end is not`() {
    server.addOtherDimensions()
    write("$nether/DIM-1/region/r.0.0.mca", "spawn chunks, which every new world has")
    pull()
    assertEquals(setOf("ops.json"), ipc.files.keys)

    visit(nether)
    server.saved.clear()
    pull()

    assertEquals(setOf("nether/DIM-1/region/r.0.0.mca", "ops.json"), ipc.files.keys)
    assertEquals(listOf(nether), server.saved)
  }

  @Test
  fun `a push puts the nether in the place of the server's own`() {
    server.addOtherDimensions()
    val before = server.getWorld(nether)
    write("$nether/DIM-1/region/r.9.9.mca", "generated here")

    val report = push("nether/level.dat" to "level", "nether/DIM-1/region/r.0.0.mca" to "a portal")

    assertEquals(HostTransferStatus.OK, report.status, report.message)
    assertEquals("a portal", file("$nether/DIM-1/region/r.0.0.mca").readText())
    assertFalse(file("$nether/DIM-1/region/r.9.9.mca").exists())
    val after = server.getWorld(nether)!!
    assertNotSame(before, after)
    assertEquals(World.Environment.NETHER, after.environment)
  }

  @Test
  fun `what a push put there counts as visited, and what is gone from it as deleted`() {
    server.addOtherDimensions()
    push("the_end/level.dat" to "level", "the_end/DIM1/region/r.0.0.mca" to "an island")
    file("${WorldsServerMock.VOID}_the_end/DIM1/region/r.0.0.mca").delete()

    pull("the_end/level.dat" to "level", "the_end/DIM1/region/r.0.0.mca" to "an island")

    assertEquals(listOf("the_end/DIM1/region/r.0.0.mca"), ipc.deleted)
  }

  @Test
  fun `a server from 26 on gets a nether from before where it imports worlds from`() {
    start(modern = true)
    server.addOtherDimensions()
    write("${WorldsServerMock.VOID}/dimensions/minecraft/the_nether/region/r.9.9.mca", "new")

    val report = push("nether/level.dat" to "level", "nether/DIM-1/region/r.0.0.mca" to "a portal")

    assertEquals(HostTransferStatus.OK, report.status, report.message)
    val directory = File(level, "dimensions/minecraft/the_nether")
    // As it came, so that the server converts it whole: the mock only moves it.
    assertEquals("a portal", File(directory, "DIM-1/region/r.0.0.mca").readText())
    assertFalse(File(directory, "region").exists(), "what it had generated is gone")
  }

  @Test
  fun `a nether of 26 is refused by an older server`() {
    server.addOtherDimensions()

    val report = push("nether/region/r.0.0.mca" to "a portal", "build/a.jar" to "jar")

    assertEquals(HostTransferStatus.FAILED, report.status)
    assertTrue(report.message!!.contains("last played on Minecraft 26 or later"), report.message)
    assertFalse(file(".propel-dev/build").exists(), "a refusal changes nothing")
  }

  @Test
  fun `a server without a nether leaves its files with the CLI`() {
    val files = arrayOf("nether/level.dat" to "level", "nether/DIM-1/region/r.0.0.mca" to "a")

    assertEquals(HostTransferStatus.OK, push(*files).status)
    pull(*files)

    assertTrue(ipc.deleted.isEmpty(), "${ipc.deleted}")
  }

  // ── Native mode ─────────────────────────────────────────────────────

  @Test
  fun `the default world is sent whole, with what differs from the snapshot's`() {
    start(modern = true)
    server.addOtherDimensions()
    val dimension = "${WorldsServerMock.VOID}/dimensions/minecraft"
    write("$dimension/overworld/region/r.0.0.mca", "a house")
    write("$dimension/the_nether/region/r.0.0.mca", "a portal")
    write("${WorldsServerMock.VOID}/players/data/$alice.dat", "position")
    write("${WorldsServerMock.VOID}/level.dat", "level")
    val known =
        mapOf("world/level.dat" to "level", "world/data/raids.dat" to "gone").mapValues {
          stampOf(it.value.byteInputStream())
        }

    sync.handlePull(HostPullDeltaRequest("d", WorldsServerMock.VOID, "MyPlugin", known))

    assertEquals(
        setOf(
            "world/dimensions/minecraft/overworld/region/r.0.0.mca",
            "world/dimensions/minecraft/the_nether/region/r.0.0.mca",
            "world/players/data/$alice.dat",
            "ops.json",
        ),
        ipc.files.keys,
    )
    // Nothing was ever pushed here: the files came with the snapshot.
    assertEquals(listOf("world/data/raids.dat"), ipc.deleted)
    assertEquals(3, server.saved.size, "${server.saved}")
    assertEquals(listOf("minecraft:save-all flush"), server.commands, "for the scoreboard")
  }

  private fun pullLevel(vararg manifest: Pair<String, String>) {
    val stamps = manifest.toMap().mapValues { stampOf(it.value.byteInputStream()) }
    sync.handlePull(HostPullDeltaRequest("d", WorldsServerMock.VOID, "MyPlugin", stamps))
  }

  @Test
  fun `up to 1_21 the other dimensions go into the level, where Paper takes them from`() {
    server.addOtherDimensions()
    write("${WorldsServerMock.VOID}/region/r.0.0.mca", "a house")
    write("$nether/DIM-1/region/r.0.0.mca", "a portal")
    write("${WorldsServerMock.VOID}_the_end/DIM1/region/r.0.0.mca", "an island")

    pullLevel("world/DIM-1/region/r.9.9.mca" to "gone")

    assertEquals(
        mapOf(
            "world/region/r.0.0.mca" to "a house",
            "world/DIM-1/region/r.0.0.mca" to "a portal",
            "world/DIM1/region/r.0.0.mca" to "an island",
            "ops.json" to "[]\n",
        ),
        ipc.files,
    )
    assertEquals(listOf("world/DIM-1/region/r.9.9.mca"), ipc.deleted)
  }

  @Test
  fun `one that the level has of its own is not mixed with the server's`() {
    server.addOtherDimensions()
    write("${WorldsServerMock.VOID}/DIM-1/region/r.0.0.mca", "never imported")
    write("$nether/DIM-1/region/r.0.0.mca", "a portal")

    pullLevel()

    assertEquals("never imported", ipc.files["world/DIM-1/region/r.0.0.mca"])
  }

  // ── The plugins it builds on ────────────────────────────────────────

  @Test
  fun `their data goes in while they wait, each by itself`() {
    dependenciesWait("Trains", "Economy")
    write("plugins/Trains/old.yml", "from the first start")
    write("plugins/Economy/old.yml", "from the first start")

    val report = push("plugins/MyPlugin/a.yml" to "a", "plugins/Trains/trains.yml" to "t")

    assertEquals(HostTransferStatus.OK, report.status, report.message)
    assertEquals("t", file("plugins/Trains/trains.yml").readText())
    assertFalse(file("plugins/Trains/old.yml").exists())
    assertTrue(file("plugins/Economy/old.yml").exists(), "there was nothing for this one")
  }

  @Test
  fun `one that is not among them gets no files, and neither does one that runs`() {
    dependenciesWait("Trains")
    assertTrue(push("plugins/Chat/a.yml" to "a").message!!.contains("no place for"))
    assertTrue(push("plugins/Trains" to "a").message!!.contains("no place for"))

    dependencies.start()
    write("plugins/Trains/a.yml", "its own")
    val late = push("plugins/Trains/a.yml" to "a", "plugins/MyPlugin/a.yml" to "a")

    assertTrue(late.message!!.startsWith("'Trains' runs already"), late.message)
    assertEquals("its own", file("plugins/Trains/a.yml").readText())
    assertFalse(file("plugins/MyPlugin").exists(), "a refusal has changed nothing")
  }

  @Test
  fun `their data comes back once they have stopped, in the opposite order`() {
    val order = mutableListOf<String>()
    fun busy(name: String) =
        MockBukkit.loadWith(Busy::class.java, PluginDescriptionFile(name, "1", "x")).apply {
          onDisabled = {
            order += name
            write("plugins/$name/data.yml", "saved by $name")
          }
        }
    val economy = busy("Economy")
    val trains = busy("Trains")
    busy("MyPlugin")
    dependenciesRun(economy, trains)

    pull("plugins/Economy/kept.yml" to "x")

    assertEquals(listOf("MyPlugin", "Trains", "Economy"), order)
    assertEquals(
        listOf("MyPlugin", "Trains").associate { "plugins/$it/data.yml" to "saved by $it" },
        ipc.files.filterKeys { it.startsWith("plugins/") },
        "this server was never given what is kept for Economy, so its own does not replace that",
    )
    assertEquals(emptyList<String>(), ipc.deleted)
  }

  @Test
  fun `what one left that did not start does not replace what is kept`() {
    dependenciesWait("Trains")
    push("plugins/Trains/a.yml" to "a", "plugins/MyPlugin/a.yml" to "a")
    dependencies.start()
    write("plugins/Trains/a.yml", "broken")
    file("plugins/MyPlugin/a.yml").delete()

    pull("plugins/Trains/a.yml" to "a", "plugins/MyPlugin/a.yml" to "a")

    assertFalse(ipc.files.keys.any { it.startsWith("plugins/Trains") }, "${ipc.files.keys}")
    assertEquals(listOf("plugins/MyPlugin/a.yml"), ipc.deleted)
  }

  // ── The plugin ──────────────────────────────────────────────────────

  @Test
  fun `the plugin is disabled first, so that it saves what it has in memory`() {
    val plugin = MockBukkit.createMockPlugin("MyPlugin")

    pull()
    assertFalse(plugin.isEnabled)
    assertEquals(HostTransferStatus.OK, pull().status, "a second time it is off already")
  }

  /** A plugin that does something in its `onDisable`. */
  open class Busy : JavaPlugin() {
    var onDisabled: () -> Unit = {}

    override fun onDisable() = onDisabled()
  }

  @Test
  fun `a world that the plugin unloads as it goes is sent all the same`() {
    loadDevWorld()
    write("dev/region/a.mca", "a")
    MockBukkit.loadWith(Busy::class.java, PluginDescriptionFile("MyPlugin", "1", "x")).onDisabled =
        {
          server.removeWorld(server.getWorld("dev") as WorldMock)
        }

    pull()

    assertEquals("a", ipc.files["world/region/a.mca"])
    assertTrue(server.saved.isEmpty(), "there is nothing left to save")
  }

  @Test
  fun `what the plugin saves on another thread is waited for`() {
    val plugin = MockBukkit.createMockPlugin("MyPlugin")
    val running = CountDownLatch(1)
    server.scheduler.runTaskAsynchronously(
        plugin,
        Runnable {
          running.countDown()
          Thread.sleep(300)
          write("plugins/MyPlugin/late.yml", "saved")
        },
    )
    assertTrue(running.await(5, TimeUnit.SECONDS))

    pull()

    assertEquals("saved", ipc.files["plugins/MyPlugin/late.yml"])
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
