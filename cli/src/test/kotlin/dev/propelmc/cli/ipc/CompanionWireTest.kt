package dev.propelmc.cli.ipc

import com.google.gson.Gson
import com.google.gson.JsonObject
import dev.propelmc.cli.config.LateStart
import dev.propelmc.cli.instant.RedefineCapability
import dev.propelmc.cli.sync.FileStamp
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Wire-codec contract: encoded CLI→companion lines carry the shapes the companion's mirrored codec
 * parses, and companion→CLI lines decode into the right [CompanionEvent]s. Unknown/malformed input
 * must decode to null (skip), never throw — the reader loop's resilience depends on it.
 */
class CompanionWireTest {

  private val gson = Gson()

  private fun parse(line: String): JsonObject = gson.fromJson(line, JsonObject::class.java)

  // ── Encoding ────────────────────────────────────────────────────────

  @Test
  fun `encodeHello carries type, token, and protocol version`() {
    val obj = parse(CompanionWire.encodeHello("secret-token"))
    assertEquals("hello", obj.get("type").asString)
    assertEquals("secret-token", obj.get("token").asString)
    assertEquals(CompanionWire.PROTOCOL_VERSION, obj.get("protocolVersion").asInt)
  }

  @Test
  fun `encodeStatus carries state and optional extras`() {
    val obj = parse(CompanionWire.encodeStatus("ready", "1.2s", null))
    assertEquals("status", obj.get("type").asString)
    assertEquals("ready", obj.get("state").asString)
    assertEquals("1.2s", obj.get("duration").asString)
    assertFalse(obj.has("message"), "absent extras must be omitted, not null-serialized")
  }

  @Test
  fun `encodeStatus with a message carries it`() {
    val obj = parse(CompanionWire.encodeStatus("error", null, "Build failed"))
    assertEquals("Build failed", obj.get("message").asString)
    assertFalse(obj.has("duration"))
  }

  @Test
  fun `encodeLoad flattens the request fields beside the type tag`() {
    val request =
        LoadRequest(
            requestId = "r1",
            jarPath = "/x.jar",
            pluginName = "Sample",
            classesDirs = listOf("/c"),
            resourcesDir = "/r",
            runtimeClasspath = listOf("/lib.jar"),
        )

    val obj = parse(CompanionWire.encodeLoad(request))

    assertEquals("load", obj.get("type").asString)
    assertEquals("r1", obj.get("requestId").asString)
    assertEquals("/x.jar", obj.get("jarPath").asString)
    assertEquals("Sample", obj.get("pluginName").asString)
    assertEquals("/c", obj.getAsJsonArray("classesDirs").single().asString)
    assertEquals("/r", obj.get("resourcesDir").asString)
    assertEquals("/lib.jar", obj.getAsJsonArray("runtimeClasspath").single().asString)
  }

  @Test
  fun `encodeInstantSwap flattens the request beside the type tag`() {
    val request =
        InstantSwapRequest(
            requestId = "i1",
            pluginName = "Sample",
            classes =
                listOf(
                    InstantClassEntry(
                        fqcn = "com.example.Foo",
                        expectedCrc32 = 42L,
                        data = "QUJD",
                    )
                ),
        )

    val obj = parse(CompanionWire.encodeInstantSwap(request))

    assertEquals("instantSwap", obj.get("type").asString)
    assertEquals("i1", obj.get("requestId").asString)
    assertEquals("Sample", obj.get("pluginName").asString)
    val entry = obj.getAsJsonArray("classes").single().asJsonObject
    assertEquals("com.example.Foo", entry.get("fqcn").asString)
    assertEquals(42L, entry.get("expectedCrc32").asLong)
    assertEquals("QUJD", entry.get("data").asString)
  }

  @Test
  fun `encodeWorldRefresh flattens the request beside the type tag`() {
    val obj = parse(CompanionWire.encodeWorldRefresh(WorldRefreshRequest("w1", "devworld")))

    assertEquals("worldRefresh", obj.get("type").asString)
    assertEquals("w1", obj.get("requestId").asString)
    assertEquals("devworld", obj.get("worldName").asString)
  }

  @Test
  fun `encodeWorldWarmup carries the request id beside the type tag`() {
    val obj = parse(CompanionWire.encodeWorldWarmup(WorldWarmupRequest("w2")))

    assertEquals("worldWarmup", obj.get("type").asString)
    assertEquals("w2", obj.get("requestId").asString)
  }

  @Test
  fun `an installation names its plugins, and its answer whose data is kept`() {
    val waiting =
        WaitingPlugin("Train_Carts", "TrainCarts.jar", LateStart.BEFORE_WORLD, listOf("TC"))
    val request = InstallPluginsRequest("i1", listOf("BKCommonLib.jar"), listOf(waiting))
    assertEquals(
        """{"requestId":"i1","loadNow":["BKCommonLib.jar"],"waiting":[{"name":"Train_Carts",""" +
            """"jar":"TrainCarts.jar","start":"before_world","provides":["TC"]}],"type":"installPlugins"}""",
        CompanionWire.encodeInstallPlugins(request),
    )

    val answer =
        """{"type":"pluginsInstalled","requestId":"i1","status":"ok",""" +
            """"loaded":["BKCommonLib"],"dependencies":["Train_Carts"],"durationMs":12}"""
    assertEquals(
        CompanionEvent.InstallReport(
            PluginsInstalled(
                "i1",
                TransferStatus.OK,
                listOf("BKCommonLib"),
                listOf("Train_Carts"),
                durationMs = 12,
            )
        ),
        CompanionWire.decode(answer),
    )
  }

  @Test
  fun `a welcome names the plugins whose data is kept, each fit to be a directory`() {
    fun namesIn(dependencies: String) =
        (CompanionWire.decode("""{"type":"welcome","protocolVersion":8$dependencies}""")
                as CompanionEvent.Welcome)
            .dependencies

    assertEquals(
        listOf("Train_Carts", "My Lib"),
        namesIn(""","dependencies":["Train_Carts","../up","a/b","",null,{"a":1},"..","My Lib"]"""),
    )
    for (none in listOf("", ""","dependencies":[]""", ""","dependencies":"Vault"""")) {
      assertEquals(emptyList<String>(), namesIn(none), none)
    }
  }

  @Test
  fun `a failed load says which plugin was the reason, if it was another`() {
    fun reasonIn(more: String) =
        (CompanionWire.decode("""{"type":"report","requestId":"r1","status":"failed"$more}""")
                as CompanionEvent.Report)
            .report
            .failedDependency

    assertEquals("Vault", reasonIn(""","failedDependency":"Vault""""))
    assertNull(reasonIn(""))
  }

  @Test
  fun `a load names the other plugins that do not run`() {
    fun pluginsIn(more: String) =
        (CompanionWire.decode("""{"type":"report","requestId":"r1","status":"ok"$more}""")
                as CompanionEvent.Report)
            .report
            .notRunning

    assertEquals(
        listOf(NotRunning("Maps", "maps-1.jar"), NotRunning("Chat")),
        pluginsIn(""","notRunning":[{"name":"Maps","jar":"maps-1.jar"},{"name":"Chat"}]"""),
    )
    assertEquals(emptyList<NotRunning>(), pluginsIn(""))
  }

  @Test
  fun `decodes an ok worldReport into the typed event`() {
    val event =
        CompanionWire.decode(
            """{"type":"worldReport","requestId":"w1","status":"ok","op":"refresh",""" +
                """"worldName":"devworld","durationMs":61}"""
        )

    val report = (event as CompanionEvent.WorldOpReport).report
    assertEquals("w1", report.requestId)
    assertEquals(WorldOpStatus.OK, report.status)
    assertEquals(WorldOp.REFRESH, report.op)
    assertEquals("devworld", report.worldName)
    assertEquals(61L, report.durationMs)
  }

  @Test
  fun `decodes a failed warmup worldReport with its message`() {
    val event =
        CompanionWire.decode(
            """{"type":"worldReport","requestId":"w2","status":"failed","op":"warmup",""" +
                """"worldName":"_propel_warmup","message":"could not unload"}"""
        )

    val report = (event as CompanionEvent.WorldOpReport).report
    assertEquals(WorldOpStatus.FAILED, report.status)
    assertEquals(WorldOp.WARMUP, report.op)
    assertEquals("could not unload", report.message)
  }

  @Test
  fun `a worldReport with unknown enum values decodes with null status and op`() {
    val event =
        CompanionWire.decode(
            """{"type":"worldReport","requestId":"w3","status":"mystery","op":"mystery"}"""
        )

    val report = (event as CompanionEvent.WorldOpReport).report
    assertNull(report.status, "unknown status must degrade to null, not throw")
    assertNull(report.op, "unknown op must degrade to null, not throw")
  }

  @Test
  fun `decodes an instantReport into the typed event`() {
    val event =
        CompanionWire.decode(
            """{"type":"instantReport","requestId":"i1","status":"ok","patched":2}"""
        )

    val report = (event as CompanionEvent.InstantReport).report
    assertEquals("i1", report.requestId)
    assertEquals(InstantSwapStatus.OK, report.status)
    assertEquals(2, report.patched)
  }

  @Test
  fun `decodes a refused instantReport with its reason`() {
    val event =
        CompanionWire.decode(
            """{"type":"instantReport","requestId":"i2","status":"refused",""" +
                """"reason":"baseline drift on com.example.Foo"}"""
        )

    val report = (event as CompanionEvent.InstantReport).report
    assertEquals(InstantSwapStatus.REFUSED, report.status)
    assertEquals("baseline drift on com.example.Foo", report.reason)
  }

  @Test
  fun `decodes the welcome capability and degrades absent or unknown values to NONE`() {
    val bodyOnly =
        CompanionWire.decode(
            """{"type":"welcome","protocolVersion":4,"serverReady":true,""" +
                """"capability":"body-only"}"""
        ) as CompanionEvent.Welcome
    assertEquals(RedefineCapability.BODY_ONLY, bodyOnly.capability)

    val absent =
        CompanionWire.decode("""{"type":"welcome","protocolVersion":4,"serverReady":false}""")
            as CompanionEvent.Welcome
    assertEquals(RedefineCapability.NONE, absent.capability)

    // A companion advertising a tier this CLI doesn't know must degrade to "can't patch",
    // never to a tier it can't honour.
    val unknown =
        CompanionWire.decode(
            """{"type":"welcome","protocolVersion":4,"serverReady":true,""" +
                """"capability":"quantum"}"""
        ) as CompanionEvent.Welcome
    assertEquals(RedefineCapability.NONE, unknown.capability)
  }

  @Test
  fun `encoded messages are single lines`() {
    val lines =
        listOf(
            CompanionWire.encodeHello("t"),
            CompanionWire.encodeStatus("building", null, null),
            CompanionWire.encodeLoad(LoadRequest("r", "/j", "P")),
        )
    for (line in lines) {
      assertFalse(line.contains("\n"), "NDJSON framing requires single-line messages: $line")
    }
  }

  @Test
  fun `the messages about files have the shape both sides know`() {
    assertEquals(
        """{"requestId":"p","worldName":"dev","pluginName":"Shop","type":"pushFiles"}""",
        CompanionWire.encodePushFiles(PushFilesRequest("p", "dev", "Shop")),
    )
    val manifest = mapOf("world/level.dat" to FileStamp(3, 4_157_704_578))
    assertEquals(
        """{"requestId":"d","worldName":"dev","pluginName":"Shop",""" +
            """"manifest":{"world/level.dat":{"size":3,"crc32":4157704578}},"running":false,""" +
            """"type":"pullDelta"}""",
        CompanionWire.encodePullDelta(PullDeltaRequest("d", "dev", "Shop", manifest)),
    )
    assertEquals("""{"type":"deployComplete"}""", CompanionWire.encodeDeployComplete())
    assertEquals("""{"type":"deployFailed"}""", CompanionWire.encodeDeployFailed())
  }

  @Test
  fun `a refresh says how to generate a world only when it is new`() {
    val request = WorldRefreshRequest("w", "dev")
    assertFalse(parse(CompanionWire.encodeWorldRefresh(request)).has("generation"))

    val generated = request.copy(generation = mapOf("level-seed" to "42"))
    val sent = parse(CompanionWire.encodeWorldRefresh(generated)).getAsJsonObject("generation")
    assertEquals("42", sent.get("level-seed").asString)
  }

  // ── Decoding ────────────────────────────────────────────────────────

  @Test
  fun `decodes a welcome with the readiness snapshot`() {
    val event =
        CompanionWire.decode("""{"type":"welcome","protocolVersion":3,"serverReady":true}""")
    val welcome = assertInstanceOf(CompanionEvent.Welcome::class.java, event)
    assertEquals(3, welcome.protocolVersion)
    assertTrue(welcome.serverReady)
  }

  @Test
  fun `a welcome with missing fields decodes with safe defaults`() {
    // A degenerate welcome must not throw; the client's version check rejects it downstream.
    val welcome =
        assertInstanceOf(
            CompanionEvent.Welcome::class.java,
            CompanionWire.decode("""{"type":"welcome"}"""),
        )
    assertEquals(0, welcome.protocolVersion)
    assertFalse(welcome.serverReady)
  }

  @Test
  fun `decodes ready and saveComplete`() {
    assertEquals(CompanionEvent.Ready, CompanionWire.decode("""{"type":"ready"}"""))
    assertEquals(CompanionEvent.SaveComplete, CompanionWire.decode("""{"type":"saveComplete"}"""))
  }

  @Test
  fun `decodes a loadProgress stage`() {
    val event =
        CompanionWire.decode("""{"type":"loadProgress","requestId":"r1","stage":"loading"}""")
    assertEquals(CompanionEvent.LoadProgress("r1", "loading"), event)
  }

  @Test
  fun `decodes a full report with a typed status`() {
    val event =
        CompanionWire.decode(
            """{"type":"report","requestId":"r1","status":"ok",""" +
                """"durationMs":42,"pluginName":"Sample"}"""
        )

    val report = assertInstanceOf(CompanionEvent.Report::class.java, event).report
    assertEquals("r1", report.requestId)
    assertEquals(LoadStatus.OK, report.status)
    assertEquals(42, report.durationMs)
    assertEquals("Sample", report.pluginName)
    assertNull(report.message)
  }

  @Test
  fun `decodes a failed report`() {
    val event =
        CompanionWire.decode(
            """{"type":"report","requestId":"r1","status":"failed",""" +
                """"durationMs":0,"pluginName":"Sample","message":"plugin.yml not found"}"""
        )
    val report = assertInstanceOf(CompanionEvent.Report::class.java, event).report
    assertEquals(LoadStatus.FAILED, report.status)
    assertEquals("plugin.yml not found", report.message)
  }

  @Test
  fun `a report with an unknown status decodes with null status`() {
    // Forward-compat: a newer companion emitting a new status must not throw; the null status
    // is treated as a failure by the waiter rather than crashing the reader.
    val event = CompanionWire.decode("""{"type":"report","requestId":"r1","status":"maybe"}""")
    val report = assertInstanceOf(CompanionEvent.Report::class.java, event).report
    assertNull(report.status)
  }

  @Test
  fun `decodes the answers about files`() {
    val pushed =
        CompanionWire.decode(
            """{"type":"filesPushed","requestId":"p","status":"ok","files":2,"bytes":9}"""
        )
    assertEquals(
        CompanionEvent.PushReport(FilesPushed("p", TransferStatus.OK, files = 2, bytes = 9)),
        pushed,
    )
    val delta =
        CompanionWire.decode(
            """{"type":"filesDelta","requestId":"d","status":"failed","skipped":["a:b"],""" +
                """"message":"no"}"""
        )
    assertEquals(
        CompanionEvent.Delta(
            FilesDelta("d", TransferStatus.FAILED, skipped = listOf("a:b"), message = "no")
        ),
        delta,
    )
    assertNull(CompanionWire.decode("""{"type":"filesPushed","files":"many"}"""))
  }

  @Test
  fun `unknown types, missing types, and malformed json decode to null`() {
    assertNull(CompanionWire.decode("""{"type":"mystery"}"""))
    assertNull(CompanionWire.decode("""{"state":"building"}"""))
    assertNull(CompanionWire.decode("{not json"))
    assertNull(CompanionWire.decode(""))
    assertNull(CompanionWire.decode("""{"type":42}"""))
  }
}
