package dev.propelmc.companion

import com.google.gson.Gson
import com.google.gson.JsonObject
import dev.propelmc.companion.CompanionSocketServer.StatusUpdate
import dev.propelmc.companion.host.HostLoadReport
import dev.propelmc.companion.host.HostLoadRequest
import dev.propelmc.companion.host.HostLoadStatus
import dev.propelmc.companion.sync.FileStamp
import dev.propelmc.companion.testing.freePort
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.BindException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.Socket
import java.net.SocketException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.logging.Logger
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/**
 * Exercises [CompanionSocketServer] against a real localhost TCP client speaking the CLI's wire
 * protocol (hand-encoded NDJSON — the CLI module's codec is mirrored, not shared). Covers the
 * handshake (token/version enforcement, welcome snapshot), message dispatch, event sends, and
 * single-client replacement.
 */
class CompanionSocketServerTest {

  private val gson = Gson()

  /** What the session's token provider answers; null is a server restored without one. */
  @Volatile private var token: String? = "session-token"
  private var port = 0
  private val statuses = CopyOnWriteArrayList<StatusUpdate>()
  private val loadRequests = CopyOnWriteArrayList<HostLoadRequest>()
  private val instantSwaps = CopyOnWriteArrayList<HostInstantSwapRequest>()
  private val worldRefreshes = CopyOnWriteArrayList<HostWorldRefreshRequest>()
  private val worldWarmups = CopyOnWriteArrayList<HostWorldWarmupRequest>()
  private val pushes = CopyOnWriteArrayList<Pair<HostPushFilesRequest, String>>()
  private val pulls = CopyOnWriteArrayList<HostPullDeltaRequest>()
  private val deploys = CopyOnWriteArrayList<String>()
  private lateinit var server: CompanionSocketServer
  private val openSockets = mutableListOf<Socket>()

  @BeforeEach
  fun setUp() {
    server =
        CompanionSocketServer(
            Logger.getLogger("test"),
            tokenProvider = { token },
            messages =
                CompanionMessages(
                    onStatus = { statuses += it },
                    onLoad = { loadRequests += it },
                    onInstantSwap = { instantSwaps += it },
                    onWorldRefresh = { worldRefreshes += it },
                    onWorldWarmup = { worldWarmups += it },
                    onPushFiles = { request, files ->
                      if (request.worldName == "unread") error("no interest in the files")
                      pushes += request to files.readBytes().decodeToString()
                    },
                    onPullDelta = { pulls += it },
                    onDeployComplete = { deploys += "complete" },
                    onDeployFailed = { deploys += "failed" },
                ),
            capability = HostRedefineCapability.BODY_ONLY,
            port = freePort(),
        )
  }

  @AfterEach
  fun tearDown() {
    openSockets.forEach { runCatching { it.close() } }
    server.close()
  }

  private class Client(socket: Socket) {
    val socket = socket
    val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
    val writer = BufferedWriter(OutputStreamWriter(socket.getOutputStream(), Charsets.UTF_8))

    fun send(line: String) {
      writer.write(line)
      writer.write("\n")
      writer.flush()
    }

    fun readLine(): String? = reader.readLine()
  }

  /** Connects and completes a valid hello/welcome handshake; returns the client + welcome. */
  private fun connect(token: String? = this.token): Pair<Client, JsonObject> {
    val socket = Socket()
    socket.connect(java.net.InetSocketAddress(InetAddress.getLoopbackAddress(), port), 2_000)
    socket.soTimeout = 5_000
    openSockets += socket
    val client = Client(socket)
    client.send(
        """{"type":"hello","token":"$token","protocolVersion":${CompanionSocketServer.PROTOCOL_VERSION}}"""
    )
    val welcomeLine = client.readLine()
    val welcome =
        if (welcomeLine == null) JsonObject()
        else gson.fromJson(welcomeLine, JsonObject::class.java)
    return client to welcome
  }

  private fun awaitTrue(what: String, condition: () -> Boolean) {
    val deadline = System.currentTimeMillis() + 5_000
    while (!condition()) {
      if (System.currentTimeMillis() > deadline) throw AssertionError("timed out waiting: $what")
      Thread.sleep(10)
    }
  }

  // ── start + token ───────────────────────────────────────────────────

  @Test
  fun `the port is reachable on an address other than loopback`() {
    // Propel's forward arrives on the guest's network address, so a loopback bind would be deaf.
    port = server.start()
    val external =
        NetworkInterface.getNetworkInterfaces()
            .asSequence()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.asSequence() }
            .firstOrNull { it is Inet4Address }
    assumeTrue(external != null, "this host has no network")
    Socket(external, port).use { assertTrue(it.isConnected) }
  }

  @Test
  fun `a port already in use fails the start`() {
    port = server.start()
    val second =
        CompanionSocketServer(Logger.getLogger("test"), { token }, CompanionMessages(), port = port)
    second.use { assertThrows(BindException::class.java) { it.start() } }
  }

  @Test
  fun `every connection is refused while there is no session token`() {
    token = null
    port = server.start()
    val (client, welcome) = connect(token = "")
    assertEquals(0, welcome.size(), "an unrestored snapshot must never welcome anybody")
    assertNull(client.readLine())

    // The token arrives from the metadata service after the restore; the same server then serves.
    token = "late-token"
    assertEquals("welcome", connect().second.get("type").asString)
  }

  @Test
  fun `a blank session token refuses every connection`() {
    token = "   "
    port = server.start()
    val (client, welcome) = connect(token = "   ")
    assertEquals(0, welcome.size(), "a blank expected token must behave as no token")
    assertNull(client.readLine())
  }

  @Test
  fun `a token replaced by a new session stops authenticating`() {
    port = server.start()
    connect()
    token = "next-session"
    assertEquals(0, connect(token = "session-token").second.size())
  }

  // ── Handshake enforcement ───────────────────────────────────────────

  @Test
  fun `a valid hello is answered with a welcome carrying the readiness snapshot`() {
    port = server.start()
    val (_, welcome) = connect()

    assertEquals("welcome", welcome.get("type").asString)
    assertEquals(CompanionSocketServer.PROTOCOL_VERSION, welcome.get("protocolVersion").asInt)
    assertFalse(welcome.get("serverReady").asBoolean, "server not marked ready yet")
    assertEquals("body-only", welcome.get("capability").asString)
  }

  @Test
  fun `a client connecting after markServerReady sees serverReady in the welcome`() {
    port = server.start()
    server.markServerReady()

    val (_, welcome) = connect()

    assertTrue(
        welcome.get("serverReady").asBoolean,
        "a late-connecting CLI must learn the server is already ready from the snapshot",
    )
  }

  @Test
  fun `a wrong token is dropped without a welcome`() {
    port = server.start()
    val (client, _) = connect(token = "wrong-token")
    assertNull(client.readLine(), "connection must be closed without a welcome")
  }

  @Test
  fun `a wrong protocol version receives our welcome version and is then closed`() {
    port = server.start()
    val (existing, _) = connect()
    val socket = Socket(InetAddress.getLoopbackAddress(), port).also { openSockets += it }
    socket.soTimeout = 5_000
    val client = Client(socket)
    client.send("""{"type":"hello","token":"$token","protocolVersion":999}""")

    val welcome = gson.fromJson(client.readLine(), JsonObject::class.java)
    assertEquals("welcome", welcome.get("type").asString)
    assertEquals(CompanionSocketServer.PROTOCOL_VERSION, welcome.get("protocolVersion").asInt)
    assertNull(client.readLine(), "mismatched client must be closed right after welcome")

    // The mismatched client must not have displaced the existing authenticated client.
    server.sendSaveComplete()
    assertEquals(
        "saveComplete",
        gson.fromJson(existing.readLine(), JsonObject::class.java).get("type").asString,
    )
  }

  @Test
  fun `a first message that is not hello is dropped`() {
    port = server.start()
    val socket = Socket(InetAddress.getLoopbackAddress(), port).also { openSockets += it }
    socket.soTimeout = 5_000
    val client = Client(socket)
    client.send("""{"type":"status","state":"building"}""")
    assertNull(client.readLine(), "non-hello first message must be dropped")
  }

  @Test
  fun `malformed hello json is dropped without killing the accept loop`() {
    port = server.start()
    val socket = Socket(InetAddress.getLoopbackAddress(), port).also { openSockets += it }
    socket.soTimeout = 5_000
    Client(socket).send("{not json")

    // The accept loop must survive: a subsequent valid handshake succeeds.
    val (_, welcome) = connect()
    assertEquals("welcome", welcome.get("type").asString)
  }

  @Test
  fun `a non-numeric protocol version is dropped without killing the accept loop`() {
    port = server.start()
    val socket = Socket(InetAddress.getLoopbackAddress(), port).also { openSockets += it }
    socket.soTimeout = 5_000
    val client = Client(socket)
    // A string protocolVersion would make Gson's asInt throw NumberFormatException. The accept loop
    // must drop just this connection — never die and leave the companion permanently undialable.
    client.send("""{"type":"hello","token":"$token","protocolVersion":"three"}""")
    assertNull(client.readLine(), "a non-numeric version must be dropped without a welcome")

    val (_, welcome) = connect()
    assertEquals("welcome", welcome.get("type").asString, "the accept loop must have survived")
  }

  @Test
  fun `a client that never sends a hello is dropped on the handshake timeout`() {
    port = server.start()
    val silent = Socket(InetAddress.getLoopbackAddress(), port).also { openSockets += it }
    silent.soTimeout = 15_000 // Longer than the server's handshake timeout so the read sees EOF.
    val reader = BufferedReader(InputStreamReader(silent.getInputStream(), Charsets.UTF_8))
    // Send nothing: the server's handshake read must time out and close the connection rather than
    // wait forever, and the accept loop must then recover.
    assertNull(reader.readLine(), "a silent client must be dropped once the handshake times out")

    val (_, welcome) = connect()
    assertEquals("welcome", welcome.get("type").asString, "the accept loop must have recovered")
  }

  // ── Message dispatch ────────────────────────────────────────────────

  @Test
  fun `a status message is dispatched with state and extras`() {
    port = server.start()
    val (client, _) = connect()

    client.send("""{"type":"status","state":"ready","duration":"1.2s"}""")

    awaitTrue("status dispatched") { statuses.isNotEmpty() }
    assertEquals(StatusUpdate("ready", "1.2s", null), statuses.single())
  }

  @Test
  fun `a load message is dispatched as a HostLoadRequest with all fields`() {
    port = server.start()
    val (client, _) = connect()

    client.send(
        """{"type":"load","requestId":"r1","jarPath":"/x.jar","pluginName":"Sample",""" +
            """"classesDirs":["/c"],"resourcesDir":"/r","runtimeClasspath":["/lib.jar"],""" +
            """"unknown":"ignored"}"""
    )

    awaitTrue("load dispatched") { loadRequests.isNotEmpty() }
    val request = loadRequests.single()
    assertEquals("r1", request.requestId)
    assertEquals("/x.jar", request.jarPath)
    assertEquals("Sample", request.pluginName)
    assertEquals(listOf("/c"), request.classesDirs)
    assertEquals("/r", request.resourcesDir)
    assertEquals(listOf("/lib.jar"), request.runtimeClasspath)
  }

  @Test
  fun `an instantSwap message is dispatched as a HostInstantSwapRequest with all fields`() {
    port = server.start()
    val (client, _) = connect()

    client.send(
        """{"type":"instantSwap","requestId":"i1","pluginName":"Sample",""" +
            """"classes":[{"fqcn":"com.example.Foo","expectedCrc32":42,"data":"QUJD"}]}"""
    )

    awaitTrue("instantSwap dispatched") { instantSwaps.isNotEmpty() }
    val request = instantSwaps.single()
    assertEquals("i1", request.requestId)
    assertEquals("Sample", request.pluginName)
    assertEquals("com.example.Foo", request.classes.single().fqcn)
    assertEquals(42L, request.classes.single().expectedCrc32)
    assertEquals("QUJD", request.classes.single().data)
  }

  @Test
  fun `a worldRefresh message is dispatched as a HostWorldRefreshRequest with all fields`() {
    port = server.start()
    val (client, _) = connect()

    client.send("""{"type":"worldRefresh","requestId":"w1","worldName":"devworld"}""")

    awaitTrue("worldRefresh dispatched") { worldRefreshes.isNotEmpty() }
    val request = worldRefreshes.single()
    assertEquals("w1", request.requestId)
    assertEquals("devworld", request.worldName)
  }

  @Test
  fun `a worldWarmup message is dispatched as a HostWorldWarmupRequest`() {
    port = server.start()
    val (client, _) = connect()

    client.send("""{"type":"worldWarmup","requestId":"w2"}""")

    awaitTrue("worldWarmup dispatched") { worldWarmups.isNotEmpty() }
    assertEquals("w2", worldWarmups.single().requestId)
  }

  @Test
  fun `a status message without a state is ignored`() {
    port = server.start()
    val (client, _) = connect()

    client.send("""{"type":"status"}""")
    client.send("""{"type":"status","state":"building"}""")

    awaitTrue("second status dispatched") { statuses.isNotEmpty() }
    assertEquals("building", statuses.single().state, "the state-less status must be dropped")
  }

  @Test
  fun `unknown message types and malformed lines are skipped without dropping the connection`() {
    port = server.start()
    val (client, _) = connect()

    client.send("""{"type":"mystery"}""")
    client.send("not json at all")
    client.send("""{"type":"status","state":"building"}""")

    awaitTrue("status after garbage dispatched") { statuses.isNotEmpty() }
    assertEquals("building", statuses.single().state)
  }

  @Test
  fun `a message whose fields have the wrong type is skipped`() {
    port = server.start()
    val (client, _) = connect()

    client.send("""{"type":"load","classesDirs":"not a list"}""")
    client.send("null")
    client.send("""{"type":"status","state":"building"}""")

    awaitTrue("status after garbage dispatched") { statuses.isNotEmpty() }
    assertEquals(0, loadRequests.size)
  }

  @Test
  fun `a callback that throws does not kill the connection`() {
    val throwing =
        CompanionSocketServer(
            Logger.getLogger("test"),
            { token },
            CompanionMessages(
                onStatus = {
                  statuses += it
                  error("plugin is disabled")
                }
            ),
            port = freePort(),
        )
    throwing.use {
      port = it.start()
      val (client, _) = connect()
      client.send("""{"type":"status","state":"building"}""")
      client.send("""{"type":"status","state":"ready"}""")
      awaitTrue("both dispatched") { statuses.size == 2 }
    }
  }

  // ── Files and deploys ───────────────────────────────────────────────

  private fun chunk(id: String, payload: String, last: Boolean) =
      """{"type":"chunk","requestId":"$id","payload":${payload.length},"last":$last}""" +
          "\n" +
          payload

  private fun Client.sendRaw(text: String) {
    writer.write(text)
    writer.flush()
  }

  @Test
  fun `a push is handed over as one stream, with what comes in between dispatched`() {
    port = server.start()
    val (client, _) = connect()

    client.send("""{"type":"pushFiles","requestId":"p","worldName":"dev","pluginName":"Sample"}""")
    client.sendRaw(chunk("p", "first\n", last = false))
    client.send("""{"type":"status","state":"building"}""")
    client.sendRaw(chunk("p", "second", last = true))
    client.send("""{"type":"status","state":"ready"}""")

    awaitTrue("everything dispatched") { statuses.size == 2 }
    assertEquals(
        listOf(HostPushFilesRequest("p", "dev", "Sample") to "first\nsecond"),
        pushes.toList(),
    )
  }

  @Test
  fun `files nobody reads do not get in the way of what follows`() {
    port = server.start()
    val (client, _) = connect()

    client.send("""{"type":"pushFiles","requestId":"p","worldName":"unread"}""")
    client.sendRaw(chunk("p", "{\"type\":", last = false))
    client.sendRaw(chunk("p", "\"x\"}\n", last = true))
    client.sendRaw(chunk("stray", "left over", last = false))
    client.send("""{"type":"status","state":"ready"}""")

    awaitTrue("status dispatched") { statuses.isNotEmpty() }
    assertTrue(pushes.isEmpty())
  }

  @Test
  fun `a connection that drops during a push clears the slot`() {
    port = server.start()
    val (client, _) = connect()
    client.send("""{"type":"pushFiles","requestId":"p","worldName":"dev"}""")
    client.sendRaw(chunk("p", "first", last = false))
    client.socket.close()

    val (next, _) = connect()
    server.sendSaveComplete()

    assertNotNull(next.readLine())
    assertTrue(pushes.isEmpty())
  }

  @Test
  fun `a pull is dispatched with its manifest`() {
    port = server.start()
    val (client, _) = connect()

    client.send(
        """{"type":"pullDelta","requestId":"d","worldName":"dev","pluginName":"Sample",""" +
            """"manifest":{"world/level.dat":{"size":3,"crc32":4157704578}}}"""
    )

    awaitTrue("pull dispatched") { pulls.isNotEmpty() }
    val manifest = mapOf("world/level.dat" to FileStamp(3, 4_157_704_578))
    assertEquals(HostPullDeltaRequest("d", "dev", "Sample", manifest), pulls.single())
  }

  @Test
  fun `the end of a deploy is dispatched, whichever it is`() {
    port = server.start()
    val (client, _) = connect()

    client.send("""{"type":"deployComplete"}""")
    client.send("""{"type":"deployFailed"}""")

    awaitTrue("both dispatched") { deploys.size == 2 }
    assertEquals(listOf("complete", "failed"), deploys.toList())
  }

  @Test
  fun `the answer to a push has its wire shape`() {
    port = server.start()
    val (client, _) = connect()

    server.sendFilesPushed(HostFilesPushed("p", HostTransferStatus.OK, files = 2, bytes = 9))

    assertEquals(
        """{"requestId":"p","status":"ok","files":2,"bytes":9,"durationMs":0,""" +
            """"type":"filesPushed"}""",
        client.readLine(),
    )
  }

  @Test
  fun `a delta is followed by its bundle`(@TempDir temp: File) {
    port = server.start()
    val (client, _) = connect()
    val bundle = File(temp, "bundle").apply { writeText("the bundle") }

    server.sendFilesDelta(
        HostFilesDelta("d", HostTransferStatus.OK, changed = 1, skipped = listOf("a:b")),
        bundle,
    )
    server.sendSaveComplete()

    val header = gson.fromJson(client.readLine(), JsonObject::class.java)
    assertEquals("filesDelta", header.get("type").asString)
    assertEquals(1, header.get("changed").asInt)
    assertEquals("a:b", header.getAsJsonArray("skipped").single().asString)
    assertEquals(
        """{"type":"chunk","requestId":"d","payload":10,"last":true}""",
        client.readLine(),
    )
    val payload = CharArray(10)
    assertEquals(10, client.reader.read(payload))
    assertEquals("the bundle", String(payload))
    assertTrue(client.readLine()!!.contains("saveComplete"))
  }

  @Test
  fun `a failed delta has no bundle, and one that cannot be read is broken off`(
      @TempDir temp: File
  ) {
    port = server.start()
    val (client, _) = connect()
    val missing = File(temp, "missing")

    server.sendFilesDelta(HostFilesDelta("a", HostTransferStatus.FAILED, message = "no"), missing)
    server.sendFilesDelta(HostFilesDelta("b", HostTransferStatus.OK), missing)
    server.sendSaveComplete()

    assertTrue(client.readLine()!!.contains("\"failed\""))
    assertTrue(client.readLine()!!.contains("\"filesDelta\""))
    assertTrue(client.readLine()!!.contains("\"abort\":true"))
    assertTrue(client.readLine()!!.contains("saveComplete"))
  }

  @Test
  fun `a delta nobody is there for is dropped`(@TempDir temp: File) {
    port = server.start()
    server.sendFilesDelta(HostFilesDelta("d", HostTransferStatus.OK), File(temp, "missing"))
    // As for every other send, there is nothing to see but that it does not throw.
  }

  @Test
  fun `a hello without an end is not read to its end`() {
    port = server.start()
    val socket = Socket(InetAddress.getLoopbackAddress(), port).also { openSockets += it }
    socket.soTimeout = 2_000 // Less than a hello may take.
    Client(socket).sendRaw("x".repeat(5_000))

    val end = runCatching { socket.inputStream.read() }

    // What it has not read turns the end of the connection into a reset on some systems.
    assertTrue(end.getOrNull() == -1 || end.exceptionOrNull() is SocketException, "$end")
    assertEquals("welcome", connect().second.get("type").asString)
  }

  @Test
  fun `a payload of an impossible size drops the connection`() {
    port = server.start()
    val (client, _) = connect()

    client.send("""{"type":"chunk","requestId":"p","payload":99999999}""")

    assertNull(client.readLine())
  }

  // ── Events out ──────────────────────────────────────────────────────

  @Test
  fun `markServerReady streams an explicit ready event to the connected client`() {
    port = server.start()
    val (client, _) = connect()

    server.markServerReady()

    val line = client.readLine()
    assertNotNull(line)
    assertEquals("ready", gson.fromJson(line, JsonObject::class.java).get("type").asString)
  }

  @Test
  fun `sendReport serializes the full report with the report type tag`() {
    port = server.start()
    val (client, _) = connect()

    server.sendReport(
        HostLoadReport(
            requestId = "r1",
            status = HostLoadStatus.OK,
            durationMs = 42,
            pluginName = "Sample",
            message = "fine",
        )
    )

    val obj = gson.fromJson(client.readLine(), JsonObject::class.java)
    assertEquals("report", obj.get("type").asString)
    assertEquals("r1", obj.get("requestId").asString)
    assertEquals("ok", obj.get("status").asString, "status must serialize as the wire value")
    assertEquals(42, obj.get("durationMs").asInt)
    assertEquals("fine", obj.get("message").asString)
  }

  @Test
  fun `sendWorldReport serializes the full report with the worldReport type tag`() {
    port = server.start()
    val (client, _) = connect()

    server.sendWorldReport(
        HostWorldReport(
            requestId = "w1",
            status = HostWorldOpStatus.FAILED,
            op = HostWorldOp.REFRESH,
            worldName = "devworld",
            durationMs = 7,
            message = "no world files",
        )
    )

    val obj = gson.fromJson(client.readLine(), JsonObject::class.java)
    assertEquals("worldReport", obj.get("type").asString)
    assertEquals("w1", obj.get("requestId").asString)
    assertEquals("failed", obj.get("status").asString, "status must serialize as the wire value")
    assertEquals("refresh", obj.get("op").asString, "op must serialize as the wire value")
    assertEquals("devworld", obj.get("worldName").asString)
    assertEquals(7, obj.get("durationMs").asInt)
    assertEquals("no world files", obj.get("message").asString)
  }

  @Test
  fun `sendSaveComplete and sendLoadProgress stream their events`() {
    port = server.start()
    val (client, _) = connect()

    server.sendSaveComplete()
    server.sendLoadProgress("r1", "loading")

    val first = gson.fromJson(client.readLine(), JsonObject::class.java)
    assertEquals("saveComplete", first.get("type").asString)
    val second = gson.fromJson(client.readLine(), JsonObject::class.java)
    assertEquals("loadProgress", second.get("type").asString)
    assertEquals("r1", second.get("requestId").asString)
    assertEquals("loading", second.get("stage").asString)
  }

  @Test
  fun `sends with no connected client are dropped without throwing`() {
    port = server.start()
    server.markServerReady()
    server.sendSaveComplete()
    server.sendLoadProgress("r1", "loading")
    // Nothing to assert beyond "no exception" — the CLI resolves via its own timeouts.
  }

  @Test
  fun `readiness is never lost when markServerReady races the handshake`() {
    // Regression for the lost-update race: handshake used to read the serverReady snapshot for the
    // welcome and install the client writer non-atomically, so a markServerReady() landing in the
    // gap set the flag while clientWriter was still null (the `ready` event dropped) yet after the
    // snapshot was read (the welcome said not-ready) — the signal vanished. Both are now held under
    // writeLock, so a racing client must always learn readiness: via the welcome snapshot, or the
    // streamed `ready` event that follows.
    repeat(40) { iteration ->
      val fresh =
          CompanionSocketServer(
              Logger.getLogger("test"),
              { token },
              CompanionMessages(),
              port = freePort(),
          )
      try {
        val port = fresh.start()
        val socket = Socket()
        socket.connect(java.net.InetSocketAddress(InetAddress.getLoopbackAddress(), port), 2_000)
        socket.soTimeout = 5_000
        openSockets += socket
        val client = Client(socket)

        // Fire readiness concurrently with the hello so they interleave around the install.
        val marker = Thread { fresh.markServerReady() }
        marker.start()
        client.send(
            """{"type":"hello","token":"$token","protocolVersion":${CompanionSocketServer.PROTOCOL_VERSION}}"""
        )
        val welcome = gson.fromJson(client.readLine(), JsonObject::class.java)
        marker.join(2_000)

        val ready =
            welcome.get("serverReady").asBoolean ||
                run {
                  // Not in the snapshot → the streamed `ready` event must arrive.
                  val next = client.readLine()
                  next != null &&
                      gson.fromJson(next, JsonObject::class.java).get("type").asString == "ready"
                }
        assertTrue(ready, "iteration $iteration lost the readiness signal")
      } finally {
        fresh.close()
      }
    }
  }

  // ── Single-client policy ────────────────────────────────────────────

  @Test
  fun `a newly authenticated connection replaces the previous one`() {
    port = server.start()
    val (first, _) = connect()
    val (second, _) = connect()

    awaitTrue("first connection closed") { first.readLine() == null }

    server.markServerReady()
    val line = second.readLine()
    assertNotNull(line, "the new connection must receive events")
    assertEquals("ready", gson.fromJson(line, JsonObject::class.java).get("type").asString)
  }

  @Test
  fun `a dropped client clears the slot and a reconnect works`() {
    port = server.start()
    val (first, _) = connect()
    first.socket.close()

    val (second, welcome) = connect()
    assertEquals("welcome", welcome.get("type").asString)
    server.sendSaveComplete()
    assertNotNull(second.readLine(), "reconnected client must receive events")
  }
}
