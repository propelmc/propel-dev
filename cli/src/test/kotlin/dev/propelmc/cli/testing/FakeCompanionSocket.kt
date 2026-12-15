package dev.propelmc.cli.testing

import com.google.gson.Gson
import com.google.gson.JsonObject
import dev.propelmc.cli.ipc.CompanionEndpoint
import dev.propelmc.cli.ipc.CompanionWire
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.IOException
import java.io.InputStreamReader
import java.io.OutputStreamWriter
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
    private val token: String = "test-token",
    private val welcomeProtocolVersion: Int = CompanionWire.PROTOCOL_VERSION,
    /** When false, the fake accepts the connection but never answers the hello (handshake hang). */
    private val answerHello: Boolean = true,
    /** Snapshot the welcome reports for `serverReady`. */
    private val serverReadyOnWelcome: Boolean = false,
    /** The redefine capability the welcome advertises; null omits the field entirely. */
    private val capability: String? = "body-only",
) : AutoCloseable {
  private val gson = Gson()
  private val serverSocket = ServerSocket()
  private val connectionReady = CountDownLatch(1)

  @Volatile private var client: Socket? = null
  @Volatile private var writer: BufferedWriter? = null

  /** Every line received from the CLI after (and including) the hello, in order. */
  val received = CopyOnWriteArrayList<String>()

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
    val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
    val out = BufferedWriter(OutputStreamWriter(socket.getOutputStream(), Charsets.UTF_8))
    val hello = reader.readLine() ?: return
    received += hello
    val helloToken = gson.fromJson(hello, JsonObject::class.java)?.get("token")?.asString
    if (!answerHello) return // Leave the CLI hanging in its handshake read.
    if (helloToken != token) {
      socket.close() // Real companion drops non-matching tokens without a welcome.
      return
    }
    out.write(
        JsonObject()
            .apply {
              addProperty("type", "welcome")
              addProperty("protocolVersion", welcomeProtocolVersion)
              addProperty("serverReady", serverReadyOnWelcome)
              capability?.let { addProperty("capability", it) }
            }
            .toString()
    )
    out.write("\n")
    out.flush()
    client = socket
    writer = out
    connectionReady.countDown()
    while (true) {
      val line = reader.readLine() ?: break
      received += line
    }
  }

  /** Blocks until a client has completed the handshake. */
  fun awaitConnection(timeoutMs: Long = 5_000) {
    check(connectionReady.await(timeoutMs, TimeUnit.MILLISECONDS)) {
      "no client completed the handshake within ${timeoutMs}ms"
    }
  }

  /** Sends one raw NDJSON line to the connected CLI. */
  fun send(line: String) {
    val out = checkNotNull(writer) { "no connected client" }
    synchronized(out) {
      out.write(line)
      out.write("\n")
      out.flush()
    }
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
