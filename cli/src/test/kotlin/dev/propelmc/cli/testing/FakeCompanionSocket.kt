package dev.propelmc.cli.testing

import com.google.gson.Gson
import com.google.gson.JsonObject
import dev.propelmc.cli.ipc.CompanionEndpoint
import dev.propelmc.cli.ipc.CompanionWire
import dev.propelmc.cli.ipc.FrameReader
import java.io.IOException
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Test double for the companion's side of the socket protocol: binds a localhost port (its
 * [endpoint] stands in for the one Propel forwards), answers the CLI's `hello` with a `welcome`,
 * records every received line, and lets tests script companion→CLI events.
 *
 * Mirrors the real `CompanionSocketServer` behavior closely enough to exercise the CLI's
 * [dev.propelmc.cli.ipc.CompanionClient] end to end over real TCP.
 */
internal class FakeCompanionSocket(
    /** What the hello has to have. A server learns another one when its metadata changes. */
    @Volatile var token: String = "test-token",
    private val welcomeProtocolVersion: Int = CompanionWire.PROTOCOL_VERSION,
    /** When false, the fake accepts the connection but never answers the hello (handshake hang). */
    private val answerHello: Boolean = true,
    /** Snapshot the welcome reports for `serverReady`. */
    private val serverReadyOnWelcome: Boolean = false,
    /** The redefine capability the welcome advertises; null omits the field entirely. */
    private val capability: String? = "body-only",
    /** The plugins that the welcome names; null omits the field entirely. */
    private val dependencies: List<String>? = null,
    /** Hears every message after the hello, on the connection's thread. */
    private val onMessage: FakeCompanionSocket.(line: String, payload: ByteArray) -> Unit =
        { _, _ ->
        },
) : AutoCloseable {
  private val gson = Gson()
  private val serverSocket = ServerSocket()
  private val connectionReady = CountDownLatch(1)

  @Volatile private var client: Socket? = null
  @Volatile private var writer: OutputStream? = null

  /** Every line received from the CLI after (and including) the hello, in order. */
  val received = CopyOnWriteArrayList<String>()

  /** The payloads of the received lines that had one, in order. */
  val payloads = CopyOnWriteArrayList<ByteArray>()

  /** Where the CLI dials, or null until [start]: a server that is still booting has none. */
  val endpoint: CompanionEndpoint?
    get() =
        if (serverSocket.isBound) CompanionEndpoint("127.0.0.1", serverSocket.localPort, token)
        else null

  fun start(): FakeCompanionSocket {
    serverSocket.bind(InetSocketAddress(InetAddress.getLoopbackAddress(), 0))
    Thread(::acceptLoop, "fake-companion-accept").apply {
      isDaemon = true
      start()
    }
    return this
  }

  private fun acceptLoop() {
    while (!serverSocket.isClosed) {
      val socket =
          try {
            serverSocket.accept()
          } catch (_: IOException) {
            return
          }
      try {
        handle(socket)
      } catch (_: IOException) {
        // Connection died mid-handshake — keep accepting.
      }
    }
  }

  private fun handle(socket: Socket) {
    val reader = FrameReader(socket.getInputStream(), CompanionWire::parse)
    val out = socket.getOutputStream()
    val hello = reader.read()?.line ?: return
    received += hello
    val helloToken = gson.fromJson(hello, JsonObject::class.java)?.get("token")?.asString
    if (!answerHello) return // Leave the CLI hanging in its handshake read.
    if (helloToken != token) {
      socket.close() // Real companion drops non-matching tokens without a welcome.
      return
    }
    val welcome =
        JsonObject().apply {
          addProperty("type", "welcome")
          addProperty("protocolVersion", welcomeProtocolVersion)
          addProperty("serverReady", serverReadyOnWelcome)
          capability?.let { addProperty("capability", it) }
          dependencies?.let { add("dependencies", gson.toJsonTree(it)) }
        }
    out.write("$welcome\n".toByteArray())
    client = socket
    writer = out
    connectionReady.countDown()
    while (true) {
      val frame = reader.read() ?: break
      if (frame.payload.isNotEmpty()) payloads += frame.payload
      received += frame.line
      onMessage(frame.line, frame.payload)
    }
  }

  /** Blocks until a client has completed the handshake. */
  fun awaitConnection(timeoutMs: Long = 5_000) {
    check(connectionReady.await(timeoutMs, TimeUnit.MILLISECONDS)) {
      "no client completed the handshake within ${timeoutMs}ms"
    }
  }

  /** Sends one raw NDJSON line to the connected CLI, with [payload] after it. */
  fun send(line: String, payload: ByteArray = ByteArray(0)) {
    val out = checkNotNull(writer) { "no connected client" }
    synchronized(out) { out.write("$line\n".toByteArray() + payload) }
  }

  fun sendReady() = send("""{"type":"ready"}""")

  fun sendSaveComplete() = send("""{"type":"saveComplete"}""")

  /** Drops the established connection, simulating a companion/server crash. */
  fun dropConnection() {
    client?.close()
  }

  /** Blocks until [count] lines have been received or the timeout elapses. */
  fun awaitReceived(count: Int, timeoutMs: Long = 5_000) {
    val deadline = System.currentTimeMillis() + timeoutMs
    while (received.size < count) {
      check(System.currentTimeMillis() < deadline) {
        "expected $count received lines, got ${received.size}: $received"
      }
      Thread.sleep(10)
    }
  }

  override fun close() {
    runCatching { client?.close() }
    runCatching { serverSocket.close() }
  }
}
