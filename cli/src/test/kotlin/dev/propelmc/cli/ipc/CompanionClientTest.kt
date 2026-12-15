package dev.propelmc.cli.ipc

import dev.propelmc.cli.instant.RedefineCapability
import dev.propelmc.cli.testing.FakeCompanionSocket
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/**
 * Exercises [CompanionClient] against a [FakeCompanionSocket] over real localhost TCP: the dial
 * loop (no address yet, dead ports, auth rejection, version mismatch), the readiness contract
 * (explicit event or welcome snapshot — never the connection itself), report matching, save
 * completion, disconnect-as-crash, and the debug tee.
 */
class CompanionClientTest {

  @TempDir lateinit var tempDir: File

  private fun connectOrFail(client: CompanionClient, timeoutMs: Long = 5_000) {
    assertEquals(CompanionClient.ConnectOutcome.Connected, client.connect(timeoutMs))
  }

  // ── Dial loop ───────────────────────────────────────────────────────

  @Test
  fun `connects once the server has an address`() {
    FakeCompanionSocket().use { companion ->
      CompanionClient({ companion.endpoint }).use { client ->
        // Start AFTER the dial loop does, like a booting server would.
        Thread {
              Thread.sleep(200)
              companion.start()
            }
            .start()

        connectOrFail(client)
        assertTrue(client.isConnected)
        companion.awaitConnection()
        val hello = companion.received.first()
        assertTrue(
            hello.contains("\"type\":\"hello\"") && hello.contains("test-token"),
            "the first message must be the authenticated hello",
        )
      }
    }
  }

  @Test
  fun `times out while the server never gets an address`() {
    CompanionClient({ null }).use { client ->
      assertEquals(CompanionClient.ConnectOutcome.TimedOut, client.connect(300))
    }
  }

  @Test
  fun `reports Died when the server dies while dialing`() {
    CompanionClient({ null }, isAlive = { false }).use { client ->
      val start = System.currentTimeMillis()
      assertEquals(CompanionClient.ConnectOutcome.Died, client.connect(10_000))
      assertTrue(System.currentTimeMillis() - start < 5_000, "death must short-circuit the dial")
    }
  }

  @Test
  fun `keeps dialing past an address nothing listens on yet`() {
    FakeCompanionSocket().use { companion ->
      companion.start()
      val dials = AtomicInteger()
      val deadPort = findDeadPort()
      val endpoint = {
        val live = companion.endpoint
        if (dials.getAndIncrement() < 3) live?.copy(port = deadPort) else live
      }

      CompanionClient(endpoint).use { client -> connectOrFail(client) }
      assertEquals(4, dials.get(), "the endpoint is asked again on every dial")
    }
  }

  @Test
  fun `an endpoint never prints its token`() {
    val endpoint = CompanionEndpoint("127.0.0.1", 7173, "secret")
    assertEquals("127.0.0.1:7173", endpoint.toString())
  }

  @Test
  fun `a companion that accepts but never answers the hello does not wedge the dial`() {
    // A squatted port can complete the TCP handshake and then say nothing; the handshake read
    // timeout must bound the attempt so the dial loop stays live.
    FakeCompanionSocket(answerHello = false).use { companion ->
      companion.start()
      CompanionClient({ companion.endpoint }).use { client ->
        assertEquals(CompanionClient.ConnectOutcome.TimedOut, client.connect(500))
        assertFalse(client.isConnected)
      }
    }
  }

  @Test
  fun `a welcome with the wrong protocol version fails fast and says what to do`() {
    FakeCompanionSocket(welcomeProtocolVersion = 99).use { companion ->
      companion.start()
      CompanionClient({ companion.endpoint }).use { client ->
        // A version-skewed companion won't heal by re-dialing, so connect() surfaces it at once
        // rather than spinning on the same mismatch until the timeout.
        val start = System.currentTimeMillis()
        val outcome = client.connect(10_000)
        val failed =
            assertInstanceOf(CompanionClient.ConnectOutcome.Incompatible::class.java, outcome)
        assertTrue(failed.message.contains("protocol 99"), failed.message)
        assertTrue(failed.message.contains("built again"), failed.message)
        assertTrue(
            System.currentTimeMillis() - start < 5_000,
            "a version mismatch must not wait out the connect timeout",
        )
        assertFalse(client.isConnected)
      }
    }
  }

  @Test
  fun `a token-rejecting companion closes the socket and the dial keeps retrying`() {
    // The fake drops non-matching tokens exactly like the real companion.
    FakeCompanionSocket(token = "real-token").use { companion ->
      companion.start()
      CompanionClient({ companion.endpoint?.copy(token = "wrong-token") }).use { client ->
        assertEquals(CompanionClient.ConnectOutcome.TimedOut, client.connect(500))
      }
      assertTrue(companion.received.size > 1, "a rejected token is worth another try")
    }
  }

  // ── Readiness ───────────────────────────────────────────────────────

  @Test
  fun `an established connection does not imply readiness`() {
    // A connection proves little. Readiness is only ever the explicit
    // streamed event (or its welcome snapshot) — never a connection side-effect.
    FakeCompanionSocket().use { companion ->
      companion.start()
      CompanionClient({ companion.endpoint }).use { client ->
        connectOrFail(client)
        assertFalse(client.serverReady)
        assertFalse(client.awaitServerReady(200), "no event → not ready, however connected")
      }
    }
  }

  @Test
  fun `the streamed ready event resolves the readiness wait`() {
    FakeCompanionSocket().use { companion ->
      companion.start()
      CompanionClient({ companion.endpoint }).use { client ->
        connectOrFail(client)
        Thread {
              companion.awaitConnection()
              Thread.sleep(100)
              companion.sendReady()
            }
            .start()

        assertTrue(client.awaitServerReady(5_000))
        assertTrue(client.serverReady)
      }
    }
  }

  @Test
  fun `the welcome snapshot alone satisfies readiness on reconnect`() {
    FakeCompanionSocket(serverReadyOnWelcome = true).use { companion ->
      companion.start()
      CompanionClient({ companion.endpoint }).use { client ->
        connectOrFail(client)
        assertTrue(client.serverReady, "welcome serverReady=true must latch immediately")
        assertTrue(client.awaitServerReady(1_000))
      }
    }
  }

  @Test
  fun `readiness wait aborts when the connection drops`() {
    FakeCompanionSocket().use { companion ->
      companion.start()
      CompanionClient({ companion.endpoint }).use { client ->
        connectOrFail(client)
        companion.awaitConnection()
        Thread {
              Thread.sleep(100)
              companion.dropConnection()
            }
            .start()

        val start = System.currentTimeMillis()
        assertFalse(client.awaitServerReady(10_000))
        assertTrue(
            System.currentTimeMillis() - start < 5_000,
            "a dropped connection is the crash signal and must short-circuit the wait",
        )
      }
    }
  }

  @Test
  fun `readiness wait aborts when the process dies`() {
    val alive = AtomicBoolean(true)
    FakeCompanionSocket().use { companion ->
      companion.start()
      CompanionClient({ companion.endpoint }, isAlive = alive::get).use { client ->
        connectOrFail(client)
        alive.set(false)
        assertFalse(client.awaitServerReady(10_000))
      }
    }
  }

  // ── Capability ──────────────────────────────────────────────────────

  @Test
  fun `the welcome capability is published on connect`() {
    FakeCompanionSocket().use { companion ->
      companion.start()
      CompanionClient({ companion.endpoint }).use { client ->
        assertEquals(RedefineCapability.NONE, client.capability, "NONE until authenticated")
        connectOrFail(client)
        assertEquals(
            RedefineCapability.BODY_ONLY,
            client.capability,
            "a connected client must report the tier the welcome advertised",
        )
      }
    }
  }

  @Test
  fun `a welcome without a capability leaves the client at NONE`() {
    FakeCompanionSocket(capability = null).use { companion ->
      companion.start()
      CompanionClient({ companion.endpoint }).use { client ->
        connectOrFail(client)
        assertEquals(
            RedefineCapability.NONE,
            client.capability,
            "an absent capability must degrade to NONE, never a guess",
        )
      }
    }
  }

  // ── Sends ───────────────────────────────────────────────────────────

  @Test
  fun `sends status and load messages the companion receives in order`() {
    FakeCompanionSocket().use { companion ->
      companion.start()
      CompanionClient({ companion.endpoint }).use { client ->
        connectOrFail(client)
        companion.awaitConnection()

        assertTrue(client.sendStatus("building"))
        assertTrue(client.sendLoadRequest(LoadRequest("r1", "/x.jar", "Sample")))

        companion.awaitReceived(3) // hello + status + load
        assertTrue(companion.received[1].contains("\"state\":\"building\""))
        assertTrue(companion.received[2].contains("\"type\":\"load\""))
        assertTrue(companion.received[2].contains("\"requestId\":\"r1\""))
      }
    }
  }

  @Test
  fun `sends before a connection report false`() {
    CompanionClient({ null }).use { client ->
      assertFalse(client.sendStatus("building"))
      assertFalse(client.sendLoadRequest(LoadRequest("r1", "/x.jar", "Sample")))
    }
  }

  // ── Reports ─────────────────────────────────────────────────────────

  @Test
  fun `awaitReport resolves Ok for a matching ok report`() {
    FakeCompanionSocket().use { companion ->
      companion.start()
      CompanionClient({ companion.endpoint }).use { client ->
        connectOrFail(client)
        companion.awaitConnection()
        companion.send("""{"type":"report","requestId":"r1","status":"ok","pluginName":"P"}""")

        val result = client.awaitReport("r1", 5_000)

        val ok = assertInstanceOf(LoadWaitResult.Ok::class.java, result)
        assertEquals("r1", ok.report.requestId)
        assertEquals(LoadStatus.OK, ok.report.status)
      }
    }
  }

  @Test
  fun `awaitReport resolves Failed with the message for a failed report`() {
    FakeCompanionSocket().use { companion ->
      companion.start()
      CompanionClient({ companion.endpoint }).use { client ->
        connectOrFail(client)
        companion.awaitConnection()
        companion.send(
            """{"type":"report","requestId":"r1","status":"failed","message":"plugin.yml not found"}"""
        )

        val result = client.awaitReport("r1", 5_000)

        val failed = assertInstanceOf(LoadWaitResult.Failed::class.java, result)
        assertEquals("plugin.yml not found", failed.message)
        assertEquals("r1", failed.report.requestId)
      }
    }
  }

  @Test
  fun `a report with an unrecognized status resolves Failed, not Ok`() {
    FakeCompanionSocket().use { companion ->
      companion.start()
      CompanionClient({ companion.endpoint }).use { client ->
        connectOrFail(client)
        companion.awaitConnection()
        companion.send("""{"type":"report","requestId":"r1","status":"exploded"}""")

        assertInstanceOf(
            LoadWaitResult.Failed::class.java,
            client.awaitReport("r1", 5_000),
            "an unknown terminal status must never be read as success",
        )
      }
    }
  }

  @Test
  fun `a stale report from a previous request is discarded`() {
    FakeCompanionSocket().use { companion ->
      companion.start()
      CompanionClient({ companion.endpoint }).use { client ->
        connectOrFail(client)
        companion.awaitConnection()
        companion.send("""{"type":"report","requestId":"OLD","status":"ok"}""")
        Thread {
              Thread.sleep(200)
              companion.send("""{"type":"report","requestId":"NEW","status":"ok"}""")
            }
            .start()

        val result = client.awaitReport("NEW", 5_000)

        val ok = assertInstanceOf(LoadWaitResult.Ok::class.java, result)
        assertEquals("NEW", ok.report.requestId, "the stale report must be dropped, not returned")
      }
    }
  }

  @Test
  fun `awaitReport times out when no report arrives`() {
    FakeCompanionSocket().use { companion ->
      companion.start()
      CompanionClient({ companion.endpoint }).use { client ->
        connectOrFail(client)
        assertEquals(LoadWaitResult.TimedOut, client.awaitReport("r1", 300))
      }
    }
  }

  @Test
  fun `awaitReport resolves ServerExited when the connection drops`() {
    FakeCompanionSocket().use { companion ->
      companion.start()
      CompanionClient({ companion.endpoint }).use { client ->
        connectOrFail(client)
        companion.awaitConnection()
        Thread {
              Thread.sleep(100)
              companion.dropConnection()
            }
            .start()

        val start = System.currentTimeMillis()
        assertEquals(LoadWaitResult.ServerExited, client.awaitReport("r1", 10_000))
        assertTrue(System.currentTimeMillis() - start < 5_000)
      }
    }
  }

  @Test
  fun `awaitReport resolves ServerExited when the process dies`() {
    val alive = AtomicBoolean(true)
    FakeCompanionSocket().use { companion ->
      companion.start()
      CompanionClient({ companion.endpoint }, isAlive = alive::get).use { client ->
        connectOrFail(client)
        alive.set(false)
        assertEquals(LoadWaitResult.ServerExited, client.awaitReport("r1", 10_000))
      }
    }
  }

  // ── Instant reports ─────────────────────────────────────────────────
  // Same await contract as load reports (one shared loop); these pin the instant mapper: the
  // typed Answered result, the stale-id drop, and the dead-process short-circuit.

  @Test
  fun `awaitInstantReport resolves Answered for the matching report and drops stale ids`() {
    FakeCompanionSocket().use { companion ->
      companion.start()
      CompanionClient({ companion.endpoint }).use { client ->
        connectOrFail(client)
        companion.awaitConnection()
        companion.send("""{"type":"instantReport","requestId":"STALE","status":"ok","patched":9}""")
        companion.send(
            """{"type":"instantReport","requestId":"i1","status":"ok","patched":1,""" +
                """"appliedClasses":["com.example.Foo"]}"""
        )

        val result = client.awaitInstantReport("i1", 5_000)

        val answered = assertInstanceOf(InstantWaitResult.Answered::class.java, result)
        assertEquals("i1", answered.report.requestId)
        assertEquals(1, answered.report.patched)
        assertEquals(listOf("com.example.Foo"), answered.report.appliedClasses)
      }
    }
  }

  @Test
  fun `awaitInstantReport resolves ServerExited when the process dies`() {
    val alive = AtomicBoolean(true)
    FakeCompanionSocket().use { companion ->
      companion.start()
      CompanionClient({ companion.endpoint }, isAlive = alive::get).use { client ->
        connectOrFail(client)
        alive.set(false)
        assertEquals(InstantWaitResult.ServerExited, client.awaitInstantReport("i1", 10_000))
      }
    }
  }

  // ── World reports ───────────────────────────────────────────────────
  // Same await contract again; these pin the world mapper and the request encodings.

  @Test
  fun `world requests are encoded onto the wire`() {
    FakeCompanionSocket().use { companion ->
      companion.start()
      CompanionClient({ companion.endpoint }).use { client ->
        connectOrFail(client)
        companion.awaitConnection()

        assertTrue(client.sendWorldRefresh(WorldRefreshRequest("w1", "devworld")))
        assertTrue(client.sendWorldWarmup(WorldWarmupRequest("w2")))

        companion.awaitReceived(3) // hello + worldRefresh + worldWarmup
        assertTrue(companion.received[1].contains("\"type\":\"worldRefresh\""))
        assertTrue(companion.received[1].contains("\"worldName\":\"devworld\""))
        assertTrue(companion.received[2].contains("\"type\":\"worldWarmup\""))
        assertTrue(companion.received[2].contains("\"requestId\":\"w2\""))
      }
    }
  }

  @Test
  fun `awaitWorldReport resolves Answered for the matching report and drops stale ids`() {
    FakeCompanionSocket().use { companion ->
      companion.start()
      CompanionClient({ companion.endpoint }).use { client ->
        connectOrFail(client)
        companion.awaitConnection()
        companion.send("""{"type":"worldReport","requestId":"STALE","status":"ok"}""")
        companion.send(
            """{"type":"worldReport","requestId":"w1","status":"ok","op":"refresh",""" +
                """"worldName":"devworld","durationMs":61}"""
        )

        val result = client.awaitWorldReport("w1", 5_000)

        val answered = assertInstanceOf(WorldWaitResult.Answered::class.java, result)
        assertEquals("w1", answered.report.requestId)
        assertEquals(WorldOpStatus.OK, answered.report.status)
        assertEquals(WorldOp.REFRESH, answered.report.op)
        assertEquals("devworld", answered.report.worldName)
      }
    }
  }

  @Test
  fun `awaitWorldReport times out without an answer and short-circuits on death`() {
    val alive = AtomicBoolean(true)
    FakeCompanionSocket().use { companion ->
      companion.start()
      CompanionClient({ companion.endpoint }, isAlive = alive::get).use { client ->
        connectOrFail(client)
        companion.awaitConnection()

        assertEquals(WorldWaitResult.TimedOut, client.awaitWorldReport("w1", 300))
        alive.set(false)
        assertEquals(WorldWaitResult.ServerExited, client.awaitWorldReport("w1", 10_000))
      }
    }
  }

  @Test
  fun `a report that arrived before the drop still wins`() {
    // Durable-result-first: the host answered and THEN the process died within the same window —
    // the reload genuinely completed, so the queued report must win over ServerExited.
    FakeCompanionSocket().use { companion ->
      companion.start()
      CompanionClient({ companion.endpoint }).use { client ->
        connectOrFail(client)
        companion.awaitConnection()
        companion.send("""{"type":"report","requestId":"r1","status":"ok"}""")
        // Give the reader thread a moment to queue the report before the drop.
        Thread.sleep(200)
        companion.dropConnection()

        assertInstanceOf(LoadWaitResult.Ok::class.java, client.awaitReport("r1", 5_000))
      }
    }
  }

  // ── Save completion ─────────────────────────────────────────────────

  @Test
  fun `awaitSaveComplete resolves on the event and times out without one`() {
    FakeCompanionSocket().use { companion ->
      companion.start()
      CompanionClient({ companion.endpoint }).use { client ->
        connectOrFail(client)
        companion.awaitConnection()

        companion.sendSaveComplete()
        assertTrue(client.awaitSaveComplete(5_000))
        assertFalse(client.awaitSaveComplete(200), "the event must be consumed exactly once")
      }
    }
  }

  @Test
  fun `awaitSaveComplete short-circuits when the connection drops`() {
    FakeCompanionSocket().use { companion ->
      companion.start()
      CompanionClient({ companion.endpoint }).use { client ->
        connectOrFail(client)
        companion.awaitConnection()
        companion.dropConnection()

        val start = System.currentTimeMillis()
        assertFalse(client.awaitSaveComplete(10_000))
        assertTrue(
            System.currentTimeMillis() - start < 5_000,
            "a dropped connection must short-circuit the save wait, not block the full timeout",
        )
      }
    }
  }

  @Test
  fun `drainSaveCompletions drops a stale completion`() {
    FakeCompanionSocket().use { companion ->
      companion.start()
      CompanionClient({ companion.endpoint }).use { client ->
        connectOrFail(client)
        companion.awaitConnection()
        companion.sendSaveComplete()
        Thread.sleep(200) // Let the reader queue it.

        client.drainSaveCompletions()

        assertFalse(
            client.awaitSaveComplete(200),
            "a stale completion must not satisfy a new save",
        )
      }
    }
  }

  // ── Progress events ─────────────────────────────────────────────────

  @Test
  fun `streamed load progress is ignored without dropping the session`() {
    FakeCompanionSocket().use { companion ->
      companion.start()
      CompanionClient({ companion.endpoint }).use { client ->
        connectOrFail(client)
        companion.awaitConnection()
        // No consumer reads loadProgress yet; the line must be skipped
        // without wedging the reader, so a following report still arrives.
        companion.send("""{"type":"loadProgress","requestId":"r1","stage":"loading"}""")
        companion.send("""{"type":"report","requestId":"r1","status":"ok"}""")

        assertInstanceOf(LoadWaitResult.Ok::class.java, client.awaitReport("r1", 5_000))
        assertTrue(client.isConnected)
      }
    }
  }

  @Test
  fun `garbage lines from the companion are skipped without dropping the session`() {
    FakeCompanionSocket().use { companion ->
      companion.start()
      CompanionClient({ companion.endpoint }).use { client ->
        connectOrFail(client)
        companion.awaitConnection()
        companion.send("not json at all")
        companion.send("""{"type":"mystery"}""")
        companion.send("""{"type":"report","requestId":"r1","status":"ok"}""")

        assertInstanceOf(LoadWaitResult.Ok::class.java, client.awaitReport("r1", 5_000))
        assertTrue(client.isConnected)
      }
    }
  }

  // ── Tee ─────────────────────────────────────────────────────────────

  @Test
  fun `the tee records both directions and the handshake, but not the token`() {
    FakeCompanionSocket().use { companion ->
      companion.start()
      val log = File(tempDir, "protocol-log.ndjson")
      CompanionClient({ companion.endpoint }, ProtocolTee(log)).use { client ->
        connectOrFail(client)
        companion.awaitConnection()
        client.sendStatus("building")
        companion.sendReady()
        val deadline = System.currentTimeMillis() + 5_000
        while (!client.serverReady && System.currentTimeMillis() < deadline) Thread.sleep(10)
      }

      val teed = log.readText()
      assertTrue(teed.contains("\"dir\":\"send\""))
      assertTrue(teed.contains("\"dir\":\"recv\""))
      assertTrue(teed.contains("hello"), "the handshake must be teed")
      assertTrue(teed.contains(ProtocolTee.HIDDEN_TOKEN))
      assertFalse(teed.contains("test-token"), "no log may hold the session token")
      assertTrue(teed.contains("welcome"))
      assertTrue(teed.contains("building"))
      assertTrue(teed.contains("ready"))
    }
  }

  /**
   * Finds a port with nothing listening on loopback by binding-and-releasing an ephemeral one.
   * Binds the loopback address explicitly: a wildcard bind can be handed a port another process
   * already holds on 127.0.0.1 only, and the "dead" port would then answer the dial.
   */
  private fun findDeadPort(): Int =
      ServerSocket(0, 0, InetAddress.getLoopbackAddress()).use { it.localPort }
}
