package dev.propelmc.cli.live

import dev.propelmc.cli.config.DevWorld
import dev.propelmc.cli.config.JavaSpec
import dev.propelmc.cli.config.ModeSelection
import dev.propelmc.cli.config.NetworkSpec
import dev.propelmc.cli.config.PluginSource
import dev.propelmc.cli.config.PropelToml
import dev.propelmc.cli.config.RecipeSynthesizer
import dev.propelmc.cli.config.ReloadMode
import dev.propelmc.cli.config.ServerSource
import dev.propelmc.cli.config.ServerSpec
import dev.propelmc.cli.config.SnapshotTuning
import dev.propelmc.cli.config.VmSpec
import dev.propelmc.cli.gradle.ProjectMetadata
import dev.propelmc.cli.instant.RedefineCapability
import dev.propelmc.cli.ipc.CompanionClient
import dev.propelmc.cli.ipc.CompanionEndpoint
import dev.propelmc.cli.ipc.LoadRequest
import dev.propelmc.cli.ipc.LoadWaitResult
import dev.propelmc.cli.ipc.ProtocolTee
import dev.propelmc.cli.ipc.TransferResult
import dev.propelmc.cli.ipc.WorldOpStatus
import dev.propelmc.cli.ipc.WorldWaitResult
import dev.propelmc.cli.ipc.newRequestId
import dev.propelmc.cli.propel.Instance
import dev.propelmc.cli.propel.PropelClient
import dev.propelmc.cli.propel.PropelConnection
import dev.propelmc.cli.propel.SpawnRequest
import dev.propelmc.cli.server.BaseSnapshot
import dev.propelmc.cli.server.BaseSnapshotPreparer
import dev.propelmc.cli.server.DevCache
import dev.propelmc.cli.server.EmbeddedJars
import dev.propelmc.cli.server.ProjectServers
import dev.propelmc.cli.server.ServerMetadata
import dev.propelmc.cli.sync.StateSync
import dev.propelmc.cli.world.DevWorldStore
import dev.propelmc.cli.world.SeedWorldTracker
import dev.propelmc.cli.world.SyncScope
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlin.random.Random
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/**
 * The steps of a session, one after the other, against the Propel on this machine. It builds a base
 * snapshot, or finds the one it built before, and kills the server it starts. `./gradlew
 * :cli:liveTest` runs it; the gate does not.
 *
 * It prints how long each step took, and leaves the companion's protocol log (with the session
 * token scrubbed) in `cli/build/live/`.
 */
@Tag("live")
class LiveSessionTest {

  @TempDir lateinit var project: Path
  @TempDir lateinit var cache: Path
  private val output = File(System.getProperty("propel.live.output"))
  private val log = CopyOnWriteArrayList<String>()
  private val scope = SyncScope(LivePlugin.WORLD, LivePlugin.NAME, listOf(LivePlugin.LIBRARY))
  private val operator = UUID(26, 3)

  /** What each server after the first drew at random. They had the same snapshot and files. */
  private val drawn = mutableListOf<List<String>>()

  private val worldProperties =
      mapOf("level-type" to "minecraft:flat", "generator-settings" to EMPTY_LAND)

  private val recipe =
      PropelToml(
          server =
              ServerSpec(
                  "paper",
                  ServerSource.Managed(System.getProperty("propel.live.paper")),
                  eula = true,
                  properties = worldProperties + ("online-mode" to false),
              ),
          plugins = listOf(PluginSource.Path("libs/library.jar")),
          // With "nat" Propel starts a server only once, unless `snapshot.bake` says otherwise.
          network = NetworkSpec(egress = System.getProperty("propel.live.egress")),
          // Small, so that it fits beside whatever else runs.
          vm = VmSpec(memoryMib = 1280),
          java = JavaSpec(heap = "640M"),
      )

  private val metadata =
      ProjectMetadata(
          jarPath = "build/libs/live.jar",
          paperApiVersion = "1.21",
          mainClass = LivePlugin.mainClassOf(LivePlugin.NAME),
          pluginName = LivePlugin.NAME,
          projectDir = ".",
          version = "1.0",
          depend = listOf(LivePlugin.LIBRARY),
      )

  private fun <T> timed(step: String, work: () -> T): T {
    val start = System.nanoTime()
    val result = work()
    println("%-52s %7d ms".format(step, (System.nanoTime() - start) / 1_000_000))
    return result
  }

  private fun <T> ok(result: TransferResult<T>): T {
    assertTrue(result is TransferResult.Ok, "$result")
    return (result as TransferResult.Ok).value
  }

  /** Waits for [text] in the server's log, and answers what comes after it. */
  private fun awaitLog(text: String): String {
    val deadline = System.currentTimeMillis() + 10_000
    while (true) {
      log.firstOrNull { text in it }
          ?.let {
            return it.substringAfter(text).trim()
          }
      check(System.currentTimeMillis() < deadline) { "\"$text\" is not in the log:\n$log" }
      Thread.sleep(20)
    }
  }

  @Test
  fun `a session from its snapshot to its end`() {
    timed("connect to Propel") { PropelConnection().open(::println) }
        .use { propel ->
          println("Propel ${propel.health().version} on ${propel.health().backend}")
          val base = prepare(propel)
          val token = UUID.randomUUID().toString()
          var server = timed("spawn") { propel.spawnInstance(spawnRequest(base, token)) }
          try {
            println("  in Propel: ${server.timingsMs}")
            propel.streamLogs(server.id) { log += it.text }.use { firstServer(server, token) }
            repeat(2) {
              log.clear()
              server = timed("reset") { propel.resetInstance(server.id) }
              println("  in Propel: ${server.timingsMs}")
              propel.streamLogs(server.id) { log += it.text }.use { nextServer(server, token) }
            }
            println("drawn at random: $drawn")
            val values = drawn.flatten()
            assertEquals(values.distinct(), values, "the servers drew the same random numbers")
            failedDeploy(propel, server, token)
          } finally {
            timed("kill") { propel.killInstance(server.id) }
          }
        }
  }

  private fun prepare(propel: PropelClient): BaseSnapshot {
    LivePlugin.writeLibrary(project.resolve("libs/library.jar"))
    val devCache = DevCache(cache)
    val preparer =
        BaseSnapshotPreparer(
            project,
            EmbeddedJars.load(),
            devCache,
            SnapshotTuning.ofThisMachine(),
        )
    val mode = ModeSelection(ReloadMode.DYNAMIC, null, instant = true)
    val needed = ProjectServers(project, devCache).get(propel, recipe, metadata, mode)
    val base =
        timed("base snapshot") {
          preparer.prepare(propel, needed) { step ->
            step.msg?.let { println("  ${step.phase}: $it") }
          }
        }
    println("  ${base.snapshot.id}, ${if (base.snapshot.cached) "cached" else "built"}")
    val again = timed("base snapshot, unchanged") { preparer.prepare(propel, needed) }
    assertTrue(again.snapshot.cached)
    assertEquals(base.snapshot.id, again.snapshot.id)
    return base
  }

  private fun spawnRequest(base: BaseSnapshot, token: String) =
      SpawnRequest(
          snapshot = base.snapshot.id,
          name = "propel-dev-live",
          metadata = ServerMetadata.of(token, base.devWorld),
          timeoutMs = 60_000,
      )

  // ── The deploys ─────────────────────────────────────────────────────

  private val devWorld = DevWorld(LivePlugin.WORLD, null, worldProperties)

  private fun firstServer(server: Instance, token: String) {
    val state = project.resolve(".propel")
    Files.createDirectories(state)
    Files.writeString(
        state.resolve("ops.json"),
        """[{"uuid":"$operator","name":"NeverJoined"}]""",
    )
    assertSame(SeedWorldTracker.State.NEW, SeedWorldTracker(project).prepare(devWorld))

    deploy(server, token) { sync ->
      // Where Paper would have to translate the library's names, the snapshot's server starts twice
      // and the library ran in the first start. Elsewhere it has never run before.
      val ranBefore = System.getProperty("propel.live.paper").startsWith("1.21")
      awaitLog("${LivePlugin.LIBRARY_KNEW}${if (ranBefore) "yes" else "null"}")
      awaitLog("${LivePlugin.FOUND}AIR")
      val pulled = timed("pull the new world") { ok(sync.pull(scope)) }
      println("  ${pulled.changes}")
      assertEquals(emptyList<String>(), pulled.skipped)
      val files = DevWorldStore(state).files(scope).keys
      for (plugin in scope.plugins) assertTrue("plugins/$plugin/config.yml" in files, "$files")
      assertTrue(files.any { it.startsWith("world/region/") }, "$files")
      assertTrue(files.any { it.startsWith("nether/") && it.endsWith(".mca") }, "$files")
      assertTrue(files.none { it.startsWith("the_end/") }, "nobody has been there")
      assertTrue(operator.toString() in Files.readString(state.resolve("ops.json")))

      val unchanged = timed("pull again") { ok(sync.pull(scope)) }
      println("  ${unchanged.changes}")
    }
  }

  private fun nextServer(server: Instance, token: String) {
    val state = project.resolve(".propel")
    assertSame(SeedWorldTracker.State.KEPT, SeedWorldTracker(project).prepare(devWorld))
    // What region files are to a compressor: nothing to gain.
    val large = state.resolve("dev-world/@plugins/${LivePlugin.NAME}/large.bin")
    Files.write(large, Random(1).nextBytes(LARGE))
    // No server has said this, so whoever knows it has read it from here.
    val library = state.resolve("dev-world/@plugins/${LivePlugin.LIBRARY}/config.yml")
    Files.writeString(library, "enabled: kept\n")

    deploy(server, token) { sync ->
      awaitLog("${LivePlugin.LIBRARY_KNEW}kept")
      awaitLog("${LivePlugin.FOUND}GOLD_BLOCK")
      awaitLog("${LivePlugin.FOUND_IN_NETHER}GOLD_BLOCK")
      drawn += listOf(awaitLog(LivePlugin.ENTITY_ID), awaitLog(LivePlugin.DICE))
      val pulled = timed("pull, with ${LARGE shr 20} MB unchanged") { ok(sync.pull(scope)) }
      println("  ${pulled.changes}")
      assertTrue(pulled.changes.bytes < LARGE, "what has not changed is not sent")
      assertTrue(operator.toString() in Files.readString(state.resolve("ops.json")))
    }
  }

  /** Brings the plugin into [server] while a player waits, and then runs [afterwards]. */
  private fun deploy(server: Instance, token: String, afterwards: (StateSync) -> Unit) {
    val companion = checkNotNull(server.forwarded(RecipeSynthesizer.COMPANION_PORT))
    val login = MinecraftLogin(checkNotNull(server.forwarded(25_565)))
    val protocol = login.protocol()
    val player = CompletableFuture.supplyAsync { login.login("Player", protocol) }

    val endpoint = CompanionEndpoint(companion.host, companion.port, token)
    val tee = ProtocolTee(File(output, "protocol-${server.id}.ndjson"))
    CompanionClient({ endpoint }, tee).use { client ->
      val connected = timed("connect to the companion") { client.connect(10_000) }
      assertSame(CompanionClient.ConnectOutcome.Connected, connected)
      assertTrue(client.awaitServerReady(10_000))
      assertTrue(client.capability != RedefineCapability.NONE, "the agent runs")
      assertEquals(listOf(LivePlugin.LIBRARY), client.dependencies)

      val sync = StateSync(DevWorldStore(project.resolve(".propel")), client)
      val jar = LivePlugin.write(project.resolve(metadata.jarPath))
      val deployed = System.nanoTime()
      val pushed = timed("push") { ok(sync.push(scope, mapOf("plugin.jar" to jar))) }
      println("  $pushed")
      val refresh = sync.refreshRequest(devWorld)
      timed("world refresh") {
        client.sendWorldRefresh(refresh)
        val answer = client.awaitWorldReport(refresh.requestId, 30_000)
        assertTrue(answer is WorldWaitResult.Answered, "$answer")
        val report = (answer as WorldWaitResult.Answered).report
        assertEquals(WorldOpStatus.OK, report.status, report.message)
      }
      val load =
          LoadRequest(newRequestId(), StateSync.guestBuildPath("plugin.jar"), LivePlugin.NAME)
      timed("load the plugin") {
        client.sendLoadRequest(load)
        val answer = client.awaitReport(load.requestId, 30_000)
        assertTrue(answer is LoadWaitResult.Ok, "$answer\n$log")
      }
      println("%-52s %7d ms".format("  all of it", (System.nanoTime() - deployed) / 1_000_000))

      Thread.sleep(200)
      assertFalse(player.isDone, "nobody gets in before the deploy is complete")
      timed("let the player in") {
        client.sendDeployComplete()
        assertSame(MinecraftLogin.Answer.Accepted, player.get(5, TimeUnit.SECONDS))
      }
      afterwards(sync)
    }
  }

  private fun failedDeploy(propel: PropelClient, server: Instance, token: String) {
    val login = MinecraftLogin(checkNotNull(server.forwarded(25_565)))
    val protocol = login.protocol()
    timed("new metadata") { propel.setMetadata(server.id, ServerMetadata.of(token, devWorld)) }
    val player = CompletableFuture.supplyAsync { login.login("Player", protocol) }
    Thread.sleep(500)
    assertFalse(player.isDone, "the new metadata announces another deploy")

    val companion = checkNotNull(server.forwarded(RecipeSynthesizer.COMPANION_PORT))
    val endpoint = CompanionEndpoint(companion.host, companion.port, token)
    CompanionClient({ endpoint }).use { client ->
      client.connect(10_000)
      client.sendDeployFailed()
      assertEquals(
          MinecraftLogin.Answer.Refused("Propel Dev: plugin failed to load — check terminal"),
          player.get(5, TimeUnit.SECONDS),
      )
    }
  }

  private companion object {
    const val LARGE = 50 shl 20

    /** Nothing lives here, as mobs would draw random numbers, too, and never the same amount. */
    const val EMPTY_LAND =
        """{"layers":[{"block":"minecraft:stone","height":1}],"biome":"minecraft:the_void"}"""
  }
}
