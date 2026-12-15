package dev.propelmc.companion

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
import java.util.logging.Logger
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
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

/** [WorldSyncHandler] on both layouts, with the answers it would send. */
class WorldSyncHandlerTest {

  @TempDir lateinit var root: File
  private lateinit var server: WorldsServerMock
  private lateinit var sync: WorldSyncHandler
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
    val now = { task: () -> Unit -> task() }
    sync =
        WorldSyncHandler(
            server,
            root,
            Logger.getLogger("sync").apply { useParentHandlers = false },
            ipc,
            WorldSyncHandler.Threads(main = now, background = now),
        )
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
    server.createWorld(org.bukkit.WorldCreator("dev"))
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
