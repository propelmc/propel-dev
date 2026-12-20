@file:Suppress("DEPRECATION") // Bukkit deprecates plugin.yml's own types; they are under test

package dev.propelmc.companion

import dev.propelmc.companion.CompanionSocketServer.StatusUpdate
import dev.propelmc.companion.host.HostLoadReport
import dev.propelmc.companion.host.HostLoadRequest
import dev.propelmc.companion.host.HostLoadResult
import dev.propelmc.companion.host.HostLoadStatus
import dev.propelmc.companion.host.HostPluginsInstalled
import dev.propelmc.companion.host.InnerPluginHost
import dev.propelmc.companion.host.ReflectionProbe
import dev.propelmc.companion.host.UnsupportedPaperVersionException
import dev.propelmc.companion.testing.FakeServerWithSpm
import dev.propelmc.companion.testing.WorldsServerMock
import dev.propelmc.companion.testing.noDependencies
import java.io.File
import java.util.logging.Logger
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import org.bukkit.Server
import org.bukkit.command.SimpleCommandMap
import org.bukkit.plugin.SimplePluginManager
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.mockbukkit.mockbukkit.MockBukkit

/**
 * Drives [CompanionMessageHandler.handleLoadRequest] / [CompanionMessageHandler.handleStatus]
 * directly (the socket server hops messages onto the main thread before they reach the handler, so
 * tests call the handler the same way) with a recording fake host and a [RecordingIpc]. Verifies
 * the contract between the CLI's socket messages and the host:
 *
 * - Each load request triggers a dispatch, streams a `loading` progress stage, and is answered with
 *   a report echoing its requestId.
 * - Failed dispatches and host-init failures answer with failed reports, never silence.
 * - Status updates drive broadcasts, the save-protection window, and the world save.
 */
class CompanionMessageHandlerTest {

  @TempDir lateinit var tempDir: File

  private lateinit var server: WorldsServerMock
  private lateinit var hostingPlugin: org.bukkit.plugin.java.JavaPlugin
  private lateinit var fakeHost: RecordingHost
  private lateinit var ipc: RecordingIpc
  private lateinit var handler: CompanionMessageHandler
  private lateinit var serverRoot: File
  private lateinit var fakeServer: FakeServerWithSpm
  private lateinit var probe: ReflectionProbe

  @BeforeEach
  fun setUp() {
    serverRoot = File(tempDir, "server").apply { mkdirs() }
    server = MockBukkit.mock(WorldsServerMock(serverRoot))
    hostingPlugin = MockBukkit.createMockPlugin("PropelDev")

    val spm = SimplePluginManager(server, SimpleCommandMap(server, mutableMapOf()))
    fakeServer = FakeServerWithSpm(server, spm)
    probe = ReflectionProbe.probe(fakeServer)
    fakeHost = RecordingHost(fakeServer, javaClass.classLoader, probe)
    ipc = RecordingIpc()

    handler = CompanionMessageHandler(hostingPlugin, { fakeHost }, ipc, serverRoot)
  }

  @AfterEach
  fun tearDown() {
    MockBukkit.unmock()
  }

  private fun request(id: String) =
      HostLoadRequest(requestId = id, jarPath = "/x.jar", pluginName = "Sample")

  // ── Dispatch + report shape ─────────────────────────────────────────

  @Test
  fun `a load request dispatches to the host and answers with an ok report`() {
    handler.handleLoadRequest(request("r1"))

    assertEquals(1, fakeHost.dispatches)
    assertEquals("r1", fakeHost.lastRequest!!.requestId)
    val report = ipc.reports.single()
    assertEquals("r1", report.requestId, "report must echo the request id for CLI matching")
    assertEquals(HostLoadStatus.OK, report.status)
    assertEquals("Sample", report.pluginName)
  }

  @Test
  fun `a load request streams the loading progress stage before the report`() {
    handler.handleLoadRequest(request("r1"))

    assertEquals(listOf("r1" to "loading"), ipc.progress)
    assertEquals(
        listOf("progress", "report"),
        ipc.order.filter { it == "progress" || it == "report" },
        "the loading stage must be streamed before the terminal report",
    )
  }

  @Test
  fun `failed dispatch answers with a failed report carrying the message`() {
    fakeHost.nextResult = HostLoadResult.Failed("plugin.yml not found", 12)
    handler.handleLoadRequest(request("r1"))

    val report = ipc.reports.single()
    assertEquals("r1", report.requestId)
    assertEquals(HostLoadStatus.FAILED, report.status)
    assertEquals("plugin.yml not found", report.message)
  }

  @Test
  fun `the outcome of a load is announced in chat`() {
    val player = server.addPlayer()
    handler.handleLoadRequest(request("r1"))
    fakeHost.nextResult = HostLoadResult.Failed("onEnable threw", 0)
    handler.handleLoadRequest(request("r2"))

    assertEquals(
        listOf("Propel Dev Sample loaded!", "Propel Dev Load failed: onEnable threw"),
        drainMessages(player),
    )
  }

  @Test
  fun `a plugin that the server loads itself is only asked after`() {
    fun answerFor(id: String): HostLoadReport {
      handler.handleLoadRequest(HostLoadRequest(requestId = id, pluginName = "Sample"))
      return ipc.reports.last().also { assertEquals(id, it.requestId) }
    }

    assertTrue("did not load 'Sample'" in answerFor("r1").message!!)

    val sample = MockBukkit.createMockPlugin("Sample")
    assertEquals(HostLoadStatus.OK, answerFor("r2").status)

    server.pluginManager.disablePlugin(sample)
    val disabled = answerFor("r3")
    assertEquals(HostLoadStatus.FAILED, disabled.status)
    assertTrue("did not enable" in disabled.message!!)
    assertEquals(0, fakeHost.dispatches)
  }

  // ── Lazy host provider ──────────────────────────────────────────────

  @Test
  fun `host provider is not invoked until the first load request arrives`() {
    var built = 0
    val lazyHandler =
        CompanionMessageHandler(
            hostingPlugin,
            {
              built++
              fakeHost
            },
            ipc,
            serverRoot,
        )

    // No request yet — native mode never sends one, so the host must not be built.
    assertEquals(0, built, "host must not be built without a load request")
    assertNull(lazyHandler.hostOrNull)

    lazyHandler.handleLoadRequest(request("r1"))
    assertEquals(1, built, "first load request builds the host")
    assertEquals(fakeHost, lazyHandler.hostOrNull)
  }

  @Test
  fun `host provider is built once and memoized across requests`() {
    var built = 0
    val lazyHandler =
        CompanionMessageHandler(
            hostingPlugin,
            {
              built++
              fakeHost
            },
            ipc,
            serverRoot,
        )

    lazyHandler.handleLoadRequest(request("r1"))
    lazyHandler.handleLoadRequest(request("r2"))

    assertEquals(1, built, "host must be built only once, then reused")
    assertEquals(2, fakeHost.dispatches)
  }

  @Test
  fun `probe failure answers with a failed report and keeps the companion running`() {
    var attempts = 0
    val failingHandler =
        CompanionMessageHandler(
            hostingPlugin,
            {
              attempts++
              throw UnsupportedPaperVersionException("Paper too old")
            },
            ipc,
            serverRoot,
        )

    failingHandler.handleLoadRequest(request("r1"))

    assertNull(failingHandler.hostOrNull, "no host is created on probe failure")
    val report = ipc.reports.single()
    assertEquals("r1", report.requestId)
    assertEquals(HostLoadStatus.FAILED, report.status)
    assertEquals("Paper too old", report.message)
    assertEquals(1, attempts)
  }

  @Test
  fun `every request after a failed init is answered echoing its own requestId`() {
    var attempts = 0
    val failingHandler =
        CompanionMessageHandler(
            hostingPlugin,
            {
              attempts++
              throw UnsupportedPaperVersionException("Paper too old")
            },
            ipc,
            serverRoot,
        )

    failingHandler.handleLoadRequest(request("r1"))
    // The CLI's waiter filters results by requestId — a later request left unanswered (or answered
    // with a stale id) would surface as a timeout instead of the real failure.
    failingHandler.handleLoadRequest(request("r2"))

    assertEquals(1, attempts, "the init must be attempted only once, not on every request")
    assertEquals(2, ipc.reports.size)
    assertEquals(
        "r2",
        ipc.reports.last().requestId,
        "the answer must echo the CURRENT request's id",
    )
    assertEquals("Paper too old", ipc.reports.last().message)
  }

  @Test
  fun `unexpected init exception is reported as a failed report, not swallowed`() {
    val failingHandler =
        CompanionMessageHandler(
            hostingPlugin,
            { throw IllegalStateException("helpMap resolution blew up") },
            ipc,
            serverRoot,
        )

    // Must not throw into the dispatch.
    failingHandler.handleLoadRequest(request("r1"))

    val report = ipc.reports.single()
    assertEquals("r1", report.requestId)
    assertEquals(HostLoadStatus.FAILED, report.status)
    assertTrue(report.message!!.contains("helpMap resolution blew up"))
  }

  /** A swapper that answers every request with [outcome], or throws when it is null. */
  private fun patchWith(outcome: InstantSwapper.Outcome?) {
    MockBukkit.createMockPlugin("Sample")
    val swapper =
        InstantSwapper(
            Logger.getLogger("scripted"),
            instrumentationProvider = {
              when (outcome) {
                is InstantSwapper.Outcome.Applied -> FakeInstrumentation()
                else -> error("agent exploded")
              }
            },
        )
    val swapping =
        CompanionMessageHandler(
            hostingPlugin,
            { fakeHost },
            ipc,
            serverRoot,
            instantSwapperProvider = { swapper },
        )
    val classes = if (outcome == null) instantRequest("p1").classes else emptyList()
    swapping.handleInstantSwap(instantRequest("p1").copy(classes = classes))
  }

  @Test
  fun `an applied patch is reported and announced`() {
    val player = server.addPlayer()
    patchWith(InstantSwapper.Outcome.Applied(0, emptyList()))

    assertEquals(HostInstantSwapStatus.OK, ipc.instantReports.single().status)
    assertEquals(listOf("Propel Dev Sample patched!"), drainMessages(player))
  }

  @Test
  fun `a swapper that throws is answered with a failed report`() {
    patchWith(null)

    val report = ipc.instantReports.single()
    assertEquals(HostInstantSwapStatus.FAILED, report.status)
    assertTrue(report.reason!!.contains("agent exploded"), report.reason)
  }

  // ── Instant swaps ───────────────────────────────────────────────────
  // A real redefinition needs live instrumentation that isn't available under MockBukkit, so
  // these pin the refusal ladder — every request is ANSWERED with a reason, never silent.

  private fun instantRequest(
      id: String,
      pluginName: String = "Sample",
      fqcn: String = "com.example.Foo",
  ) =
      HostInstantSwapRequest(
          requestId = id,
          pluginName = pluginName,
          classes =
              listOf(
                  HostInstantClassEntry(
                      fqcn = fqcn,
                      expectedCrc32 = 42L,
                      data = java.util.Base64.getEncoder().encodeToString(byteArrayOf(1, 2, 3)),
                  )
              ),
      )

  @Test
  fun `an instant swap for an unloaded plugin is refused with the reason echoed on the id`() {
    handler.handleInstantSwap(instantRequest("i1"))

    val report = ipc.instantReports.single()
    assertEquals("i1", report.requestId, "the report must echo the request id for CLI matching")
    assertEquals(HostInstantSwapStatus.REFUSED, report.status)
    assertTrue(
        report.reason!!.contains("not loaded"),
        "the refusal must say why; got: ${report.reason}",
    )
  }

  @Test
  fun `an instant swap without instrumentation is refused, never silent`() {
    MockBukkit.createMockPlugin("Sample") // loaded natively, so the loader resolves

    handler.handleInstantSwap(instantRequest("i3"))

    val report = ipc.instantReports.single()
    assertEquals("i3", report.requestId)
    assertEquals(HostInstantSwapStatus.REFUSED, report.status)
    assertTrue(
        report.reason!!.contains("instrumentation"),
        "the refusal must name the missing agent; got: ${report.reason}",
    )
  }

  @Test
  fun `an instant swap naming a different plugin than the hosted one is refused as not loaded`() {
    // The host owns exactly one plugin. Answering a request for someone else
    // with the hosted plugin's loader would push the refusal down into the swapper, which can only
    // report it as "no load record" — true of the wrong class, and useless to whoever reads it.
    val hosted = MockBukkit.createMockPlugin("Hosted")
    MockBukkit.createMockPlugin(
        "Sample"
    ) // also loaded natively: the host branch must not fall through
    val hostingOther =
        object : RecordingHost(fakeServer, javaClass.classLoader, probe) {
          override fun current() = hosted
        }
    val otherHandler = CompanionMessageHandler(hostingPlugin, { hostingOther }, ipc, serverRoot)
    otherHandler.handleLoadRequest(request("r1")) // memoizes the host
    ipc.instantReports.clear()

    otherHandler.handleInstantSwap(instantRequest("i4", pluginName = "Sample"))

    val report = ipc.instantReports.single()
    assertEquals(HostInstantSwapStatus.REFUSED, report.status)
    assertTrue(
        report.reason!!.contains("Sample is not loaded"),
        "the refusal must name the plugin that isn't hosted; got: ${report.reason}",
    )
  }

  @Test
  fun `an instant swap for a hosted plugin that a save has stopped is refused`() {
    val hosted = MockBukkit.createMockPlugin("Sample")
    val hosting =
        object : RecordingHost(fakeServer, javaClass.classLoader, probe) {
          override fun current() = hosted
        }
    val itsHandler = CompanionMessageHandler(hostingPlugin, { hosting }, ipc, serverRoot)
    itsHandler.handleLoadRequest(request("r1"))
    server.pluginManager.disablePlugin(hosted)

    itsHandler.handleInstantSwap(instantRequest("i6"))

    assertTrue("Sample is not loaded" in ipc.instantReports.last().reason!!)
  }

  @Test
  fun `an instant swap for a disabled native plugin is refused as not loaded`() {
    // A disabled plugin's classes may still be resident, but the server has shut it down —
    // redefining into it is never what the CLI vouched for.
    val sample = MockBukkit.createMockPlugin("Sample")
    server.pluginManager.disablePlugin(sample)

    handler.handleInstantSwap(instantRequest("i5"))

    val report = ipc.instantReports.single()
    assertEquals(HostInstantSwapStatus.REFUSED, report.status)
    assertTrue(
        // Not a bare "not loaded" check: the swapper's own "instrumentation agent not loaded"
        // would satisfy that, and this must refuse before the swapper is ever reached.
        report.reason!!.contains("Sample is not loaded"),
        "a disabled plugin must be refused before the swapper runs; got: ${report.reason}",
    )
  }

  /**
   * A real [InstantSwapper] over a fake agent whose CRC registry answers a define record that
   * matches nothing — i.e. every request lands on the define-mismatch branch, which is where the
   * source-bytes fallback (and the refusal that replaces it) lives. The patched class is this test
   * class itself, so the force-load resolves against the app classloader.
   */
  private fun mismatchingSwapper() =
      InstantSwapper(
          Logger.getLogger("mismatchingSwapper"),
          instrumentationProvider = { FakeInstrumentation() },
          loadedCrcProvider = { _, _ -> 0xD1FFL },
          wasPatchedProvider = { _, _ -> false },
          crcUpdater = { _, _, _ -> },
      )

  private val loadableFqcn = "dev.propelmc.companion.CompanionMessageHandlerTest"

  @Test
  fun `a legacy native plugin is denied the source-bytes fallback`() {
    // No api-version in plugin.yml means Paper treats the plugin as legacy, and Commodore's
    // rewrite is then semantic (NMS renames, material conversion) rather than a re-encode.
    // Vouching for raw build bytes there would strip the rewrite and the method would die with
    // NoSuchMethodError at the next call.
    val sample = MockBukkit.createMockPlugin("Sample")
    assertNull(sample.description.apiVersion, "the fixture must be a legacy plugin to be a test")
    val legacyHandler =
        CompanionMessageHandler(
            hostingPlugin,
            { fakeHost },
            ipc,
            serverRoot,
            instantSwapperProvider = { mismatchingSwapper() },
        )

    legacyHandler.handleInstantSwap(instantRequest("i6", fqcn = loadableFqcn))

    val report = ipc.instantReports.single()
    assertEquals(HostInstantSwapStatus.REFUSED, report.status)
    assertTrue(
        report.reason!!.contains("rewrites"),
        "the refusal must name the define-time rewrite; got: ${report.reason}",
    )
  }

  @Test
  fun `a hosted plugin keeps the source-bytes fallback`() {
    // The dev host defines the inner plugin's classes itself and applies no rewrite, so a define
    // mismatch there still gets to consult the loader's source bytes — the refusal is the ordinary
    // drift one, not the legacy-rewrite one.
    val hosted = MockBukkit.createMockPlugin("Sample")
    val hostingSample =
        object : RecordingHost(fakeServer, javaClass.classLoader, probe) {
          override fun current() = hosted
        }
    val hostedHandler =
        CompanionMessageHandler(
            hostingPlugin,
            { hostingSample },
            ipc,
            serverRoot,
            instantSwapperProvider = { mismatchingSwapper() },
        )
    hostedHandler.handleLoadRequest(request("r1")) // memoizes the host
    ipc.instantReports.clear()

    hostedHandler.handleInstantSwap(instantRequest("i7", fqcn = loadableFqcn))

    val report = ipc.instantReports.single()
    assertEquals(HostInstantSwapStatus.REFUSED, report.status)
    assertTrue(
        report.reason!!.contains("baseline drift"),
        "a hosted plugin must reach the source-bytes check; got: ${report.reason}",
    )
  }

  // ── World refresh / warmup ──────────────────────────────────────────

  @Test
  fun `a failed world refresh is answered with a failed report echoing the requestId`() {
    // The default provider builds a real WorldRefresher against serverRoot; with no synced world
    // files the refusal comes from the primitive and must reach the wire, never silence.
    handler.handleWorldRefresh(HostWorldRefreshRequest(requestId = "w1", worldName = "devworld"))

    val report = ipc.worldReports.single()
    assertEquals("w1", report.requestId)
    assertEquals(HostWorldOpStatus.FAILED, report.status)
    assertEquals(HostWorldOp.REFRESH, report.op)
    assertNotNull(report.message)
  }

  @Test
  fun `a successful world refresh is answered with an ok report`() {
    server.addDefaultWorld()
    File(serverRoot, "devworld").mkdirs()
    File(serverRoot, "devworld/level.dat").writeText("level")

    handler.handleWorldRefresh(HostWorldRefreshRequest(requestId = "w2", worldName = "devworld"))

    val report = ipc.worldReports.single()
    assertEquals("w2", report.requestId)
    assertEquals(HostWorldOpStatus.OK, report.status)
    assertEquals(HostWorldOp.REFRESH, report.op)
    assertEquals("devworld", report.worldName)
  }

  @Test
  fun `those that start before the world do so before it is there`() {
    server.addDefaultWorld()
    val seen = mutableListOf<Boolean>()
    val early =
        CompanionMessageHandler(
            hostingPlugin,
            { error("no plugin is loaded here") },
            ipc,
            serverRoot,
            beforeWorld = { seen += server.getWorld("devworld") == null },
        )

    early.handleWorldWarmup(HostWorldWarmupRequest(requestId = "w1"))
    early.handleWorldRefresh(HostWorldRefreshRequest("w2", "devworld", emptyMap()))

    assertEquals(listOf(true), seen)
    assertNotNull(server.getWorld("devworld"))
  }

  @Test
  fun `a refresh passes on how to generate a world that is new`() {
    server.addDefaultWorld()
    val generation = mapOf("level-type" to "flat")

    handler.handleWorldRefresh(HostWorldRefreshRequest("w2", "devworld", generation))

    assertEquals(HostWorldOpStatus.OK, ipc.worldReports.single().status)
    assertNotNull(server.getWorld("devworld"))
  }

  @Test
  fun `a world warmup is answered with an ok report`() {
    server.addDefaultWorld()
    handler.handleWorldWarmup(HostWorldWarmupRequest(requestId = "w3"))

    val report = ipc.worldReports.single()
    assertEquals("w3", report.requestId)
    assertEquals(HostWorldOpStatus.OK, report.status)
    assertEquals(HostWorldOp.WARMUP, report.op)
  }

  @Test
  fun `a throwing world operation is answered with a failed report, not silence`() {
    val throwingHandler =
        CompanionMessageHandler(
            hostingPlugin,
            { fakeHost },
            ipc,
            serverRoot,
            worldRefresherProvider = { error("boom") },
        )

    throwingHandler.handleWorldRefresh(HostWorldRefreshRequest(requestId = "w4", worldName = "x"))

    val report = ipc.worldReports.single()
    assertEquals("w4", report.requestId)
    assertEquals(HostWorldOpStatus.FAILED, report.status)
    assertTrue(
        report.message!!.contains("boom"),
        "the real cause must ride the report; got: ${report.message}",
    )
  }

  // ── Status updates ──────────────────────────────────────────────────

  @Test
  fun `building leaves world edits unblocked and ready clears save protection`() {
    handler.handleStatus(StatusUpdate("building", null, null))
    assertFalse(handler.blockWorldEdits, "building must not disturb the live world")

    handler.handleStatus(StatusUpdate("saving", null, null))
    assertTrue(handler.blockWorldEdits, "saving must block world edits")

    handler.handleStatus(StatusUpdate("ready", "1.2s", null))
    assertFalse(handler.blockWorldEdits, "ready must unblock world edits")
  }

  @Test
  fun `saving blocks world edits, performs the save, and answers with saveComplete`() {
    handler.handleStatus(StatusUpdate("saving", null, null))

    assertTrue(handler.blockWorldEdits, "saving must block world edits")
    assertEquals(1, ipc.saveCompletions, "the save must be answered with a saveComplete event")
  }

  @Test
  fun `the world save is flushed, and saveComplete is sent only after every flushed save returns`() {
    val worldA = FlushRecordingWorld(ipc)
    val worldB = FlushRecordingWorld(ipc)
    server.addWorld(worldA)
    server.addWorld(worldB)

    handler.handleStatus(StatusUpdate("saving", null, null))

    // The unflushed save returns before region files are
    // written, so the CLI would copy a world the saver is still writing.
    assertEquals(listOf(true), worldA.flushArgs, "world A must be saved with flush=true")
    assertEquals(listOf(true), worldB.flushArgs, "world B must be saved with flush=true")
    assertEquals(
        listOf(0, 0),
        listOf(worldA.completionsWhenSaved, worldB.completionsWhenSaved),
        "saveComplete must not be sent before the flushed saves return",
    )
    assertEquals(1, ipc.saveCompletions)
  }

  @Test
  fun `a save that fails is never confirmed`() {
    server.addWorld(
        object : org.mockbukkit.mockbukkit.world.WorldMock() {
          override fun save(flush: Boolean): Unit = throw java.io.IOException("disk full")
        }
    )
    handler.handleStatus(StatusUpdate("saving", null, null))
    assertEquals(0, ipc.saveCompletions, "the CLI must not copy a world that was not saved")
  }

  @Test
  fun `status transitions broadcast to online players`() {
    val player = server.addPlayer()

    handler.handleStatus(StatusUpdate("building", null, null))
    handler.handleStatus(StatusUpdate("ready", "1.2s", null))
    handler.handleStatus(StatusUpdate("error", null, "Build failed"))

    val messages = drainMessages(player)
    assertTrue(messages.any { it.contains("Rebuilding...") }, "saw: $messages")
    assertTrue(messages.any { it.contains("Ready 1.2s") }, "saw: $messages")
    assertTrue(messages.any { it.contains("Build failed") }, "saw: $messages")
  }

  @Test
  fun `an error status without a message falls back to the generic broadcast`() {
    val player = server.addPlayer()
    handler.handleStatus(StatusUpdate("error", null, null))
    assertTrue(drainMessages(player).any { it.contains("Build error") })
  }

  @Test
  fun `an unknown status state is ignored without throwing`() {
    handler.handleStatus(StatusUpdate("mystery", null, null))
    assertFalse(handler.blockWorldEdits)
    assertEquals(0, ipc.saveCompletions)
  }

  // ── helpers ─────────────────────────────────────────────────────────

  /**
   * Drains a mock player's queued messages to plain text so broadcasts can be asserted by content.
   */
  private fun drainMessages(player: org.mockbukkit.mockbukkit.entity.PlayerMock): List<String> =
      generateSequence { player.nextComponentMessage() }
          .map { PlainTextComponentSerializer.plainText().serialize(it) }
          .toList()

  /**
   * Records each `save(flush)` argument plus how many saveComplete events had been sent when the
   * save ran — proving the completion is sent only after the flushed saves return.
   */
  private class FlushRecordingWorld(private val ipc: RecordingIpc) :
      org.mockbukkit.mockbukkit.world.WorldMock() {
    val flushArgs = mutableListOf<Boolean>()
    var completionsWhenSaved = -1

    override fun save(flush: Boolean) {
      flushArgs += flush
      completionsWhenSaved = ipc.saveCompletions
    }
  }

  /** Records everything the handler sends, plus the relative ordering of sends. */
  private class RecordingIpc : CompanionIpc {
    val reports = mutableListOf<HostLoadReport>()
    val instantReports = mutableListOf<HostInstantSwapReport>()
    val worldReports = mutableListOf<HostWorldReport>()
    val progress = mutableListOf<Pair<String, String>>()
    var saveCompletions = 0
    val order = mutableListOf<String>()

    override fun sendReport(report: HostLoadReport) {
      reports += report
      order += "report"
    }

    override fun sendInstantReport(report: HostInstantSwapReport) {
      instantReports += report
      order += "instantReport"
    }

    override fun sendSaveComplete() {
      saveCompletions++
      order += "saveComplete"
    }

    override fun sendLoadProgress(requestId: String, stage: String) {
      progress += requestId to stage
      order += "progress"
    }

    override fun sendWorldReport(report: HostWorldReport) {
      worldReports += report
      order += "worldReport"
    }

    override fun sendFilesPushed(report: HostFilesPushed) = error("not this handler's")

    override fun sendPluginsInstalled(report: HostPluginsInstalled) = error("not this handler's")

    override fun sendFilesDelta(header: HostFilesDelta, bundle: File?) = error("not this handler's")
  }

  /** Open InnerPluginHost subclass that records dispatches for assertion. */
  private open class RecordingHost(
      server: Server,
      cl: ClassLoader,
      probe: ReflectionProbe,
  ) :
      InnerPluginHost(
          server,
          cl,
          probe,
          Logger.getLogger("RecordingHost"),
          noDependencies(server),
      ) {
    var dispatches: Int = 0
    var lastRequest: HostLoadRequest? = null
    var nextResult: HostLoadResult = HostLoadResult.Ok("Sample", 5)

    override fun handleRequest(request: HostLoadRequest): HostLoadResult {
      dispatches++
      lastRequest = request
      return nextResult
    }

    override fun current(): org.bukkit.plugin.java.JavaPlugin? = null
  }
}
