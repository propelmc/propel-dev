package dev.propelmc.companion

import com.google.gson.Gson
import com.google.gson.JsonObject
import dev.propelmc.companion.testing.freePort
import java.io.BufferedWriter
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.logging.Logger
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Replays the CLI→companion direction of the world-refresh session REALLY captured against Paper
 * 1.21.11, `fixtures/protocol-log-world-refresh.ndjson`, into a live [CompanionSocketServer] over
 * TCP. The CLI module's twin replays the companion→CLI direction. The captured hello is re-stamped
 * with this server's token and protocol version but otherwise sent verbatim.
 */
class WorldRefreshReplayTest {

  private companion object {
    const val TOKEN = "replay-token"
  }

  private val gson = Gson()

  private fun capturedSends(): List<String> =
      checkNotNull(javaClass.getResourceAsStream("/fixtures/protocol-log-world-refresh.ndjson")) {
            "captured fixture missing from test resources"
          }
          .bufferedReader()
          .readLines()
          .filter { it.isNotBlank() }
          .map { gson.fromJson(it, JsonObject::class.java) }
          .filter { it.get("dir").asString == "send" }
          .map { it.get("line").asString }

  @Test
  fun `the companion parses and dispatches a real world-refresh session verbatim`() {
    val statuses = CopyOnWriteArrayList<CompanionSocketServer.StatusUpdate>()
    val refreshes = CopyOnWriteArrayList<HostWorldRefreshRequest>()
    val warmups = CopyOnWriteArrayList<HostWorldWarmupRequest>()
    val server =
        CompanionSocketServer(
            Logger.getLogger("replay"),
            tokenProvider = { TOKEN },
            messages =
                CompanionMessages(
                    onStatus = { statuses += it },
                    onWorldRefresh = { refreshes += it },
                    onWorldWarmup = { warmups += it },
                ),
            port = freePort(),
        )
    try {
      val port = server.start()
      val socket = Socket()
      socket.connect(
          InetSocketAddress(InetAddress.getLoopbackAddress(), port),
          2_000,
      )
      socket.use {
        it.soTimeout = 5_000
        val writer = BufferedWriter(OutputStreamWriter(it.getOutputStream(), Charsets.UTF_8))
        val reader = InputStreamReader(it.getInputStream(), Charsets.UTF_8).buffered()

        val sends = capturedSends()
        // The captured hello, re-stamped for this server instance — see the class doc.
        val hello =
            gson.fromJson(sends.first(), JsonObject::class.java).apply {
              addProperty("token", TOKEN)
              addProperty("protocolVersion", CompanionSocketServer.PROTOCOL_VERSION)
            }
        writer.write(hello.toString())
        writer.write("\n")
        writer.flush()
        val welcome = gson.fromJson(reader.readLine(), JsonObject::class.java)
        assertEquals("welcome", welcome.get("type").asString)

        for (line in sends.drop(1)) {
          writer.write(line)
          writer.write("\n")
        }
        writer.flush()

        awaitTrue("all world messages dispatched") {
          statuses.size == 1 && warmups.size == 1 && refreshes.size == 3
        }
      }

      assertEquals("saving", statuses.single().state, "the real session triggered a flushed save")
      assertTrue(warmups.single().requestId.isNotEmpty())
      assertEquals(
          listOf("devworld", "devworld", "never_synced"),
          refreshes.map { it.worldName },
          "the captured refreshes must arrive with their world names intact",
      )
      assertTrue(refreshes.all { it.requestId.isNotEmpty() })
    } finally {
      server.close()
    }
  }

  private fun awaitTrue(what: String, condition: () -> Boolean) {
    val deadline = System.currentTimeMillis() + 5_000
    while (!condition()) {
      if (System.currentTimeMillis() > deadline) throw AssertionError("timed out waiting: $what")
      Thread.sleep(10)
    }
  }
}
