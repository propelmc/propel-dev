package dev.propelmc.companion

import com.google.gson.Gson
import com.google.gson.JsonObject
import dev.propelmc.companion.CompanionSocketServer.StatusUpdate
import dev.propelmc.companion.host.HostLoadRequest
import dev.propelmc.companion.testing.freePort
import java.io.BufferedWriter
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.logging.Logger
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Replays the CLI→companion direction of a REAL captured protocol log,
 * `fixtures/protocol-log-real-session.ndjson`, into a live [CompanionSocketServer] over TCP. It was
 * recorded from a dev session against Paper 1.21.4 at protocol v4; only its local paths and package
 * names were rewritten.
 *
 * This pins the companion's parse of what a real CLI sends; the CLI module's twin test replays the
 * companion→CLI direction. The captured hello is re-stamped with this server's token and protocol
 * version but otherwise sent verbatim.
 */
class ProtocolLogReplayTest {

  private companion object {
    const val TOKEN = "replay-token"
  }

  private val gson = Gson()

  private fun capturedSends(): List<String> =
      checkNotNull(javaClass.getResourceAsStream("/fixtures/protocol-log-real-session.ndjson")) {
            "captured fixture missing from test resources"
          }
          .bufferedReader()
          .readLines()
          .filter { it.isNotBlank() }
          .map { gson.fromJson(it, JsonObject::class.java) }
          .filter { it.get("dir").asString == "send" }
          .map { it.get("line").asString }

  private val statuses = CopyOnWriteArrayList<StatusUpdate>()
  private val loads = CopyOnWriteArrayList<HostLoadRequest>()
  private val instantSwaps = CopyOnWriteArrayList<HostInstantSwapRequest>()

  /** Plays the captured session into a live server and waits for it to have been dispatched. */
  private fun replay() {
    val server =
        CompanionSocketServer(
            Logger.getLogger("replay"),
            tokenProvider = { TOKEN },
            messages =
                CompanionMessages(
                    onStatus = { statuses += it },
                    onLoad = { loads += it },
                    onInstantSwap = { instantSwaps += it },
                ),
            port = freePort(),
        )
    server.use {
      val address = InetSocketAddress(InetAddress.getLoopbackAddress(), server.start())
      Socket().use { socket ->
        socket.connect(address, 2_000)
        socket.soTimeout = 5_000
        val writer = BufferedWriter(OutputStreamWriter(socket.getOutputStream(), Charsets.UTF_8))
        val reader = InputStreamReader(socket.getInputStream(), Charsets.UTF_8).buffered()

        // The token is per session and the protocol version per era. Neither is a wire-shape fact,
        // and version negotiation has its own coverage in CompanionSocketServerTest.
        val sends = capturedSends()
        val hello =
            gson.fromJson(sends.first(), JsonObject::class.java).apply {
              addProperty("token", TOKEN)
              addProperty("protocolVersion", CompanionSocketServer.PROTOCOL_VERSION)
            }
        writer.write("$hello\n")
        writer.flush()
        val welcome = gson.fromJson(reader.readLine(), JsonObject::class.java)
        assertEquals("welcome", welcome.get("type").asString)
        assertTrue(welcome.has("capability"), "a welcome advertises the redefine capability")

        // Everything after the hello, byte for byte as the real CLI sent it.
        sends.drop(1).forEach { writer.write("$it\n") }
        writer.flush()

        val deadline = System.currentTimeMillis() + 5_000
        while (!dispatchedAll() && System.currentTimeMillis() < deadline) Thread.sleep(10)
      }
    }
  }

  private fun dispatchedAll() = statuses.size >= 11 && loads.size >= 3 && instantSwaps.size >= 2

  @Test
  fun `the companion parses and dispatches a real CLI session verbatim`() {
    replay()

    // The session's arc: ready after the first load, then building and ready per rebuild (reload,
    // instant patch, reload, instant patch, no change).
    assertEquals(
        listOf("ready") + List(5) { listOf("building", "ready") }.flatten(),
        statuses.map { it.state },
    )
    assertNotNull(statuses.first().duration, "the real ready status carried a duration")

    // The first load and the two structural edits.
    assertEquals(3, loads.size)
    for (load in loads) {
      assertEquals("smoketest", load.pluginName)
      assertTrue(load.requestId.isNotEmpty())
      assertTrue(load.jarPath.endsWith("smoketest-1.0.0.jar"))
      assertTrue(load.classesDirs.isNotEmpty())
    }

    // The two body edits, carrying decodable class bytes and expected CRCs.
    assertEquals(2, instantSwaps.size)
    for (swap in instantSwaps) {
      assertEquals("smoketest", swap.pluginName)
      assertTrue(swap.requestId.isNotEmpty())
      assertTrue(swap.classes.isNotEmpty())
      for (entry in swap.classes) {
        assertTrue(entry.fqcn.isNotEmpty())
        assertTrue(entry.expectedCrc32 != 0L)
        assertTrue(Base64.getDecoder().decode(entry.data).isNotEmpty())
      }
    }
  }
}
