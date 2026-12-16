package dev.propelmc.companion

import com.google.gson.Gson
import com.google.gson.JsonObject
import dev.propelmc.companion.host.HostLoadRequest
import dev.propelmc.companion.testing.freePort
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.logging.Logger
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Replays what a real CLI sent in a deploy to Paper 26.3 at protocol 8,
 * `fixtures/protocol-log-deploy.ndjson`, into a live [CompanionSocketServer]. Only its token was
 * replaced, and here the version in its hello: later ones only added messages. A log has no
 * payloads, so zeros of the same length stand in for them. The CLI module's twin replays the other
 * direction.
 */
class DeployReplayTest {

  private val gson = Gson()

  private fun capturedSends(): List<String> =
      checkNotNull(javaClass.getResourceAsStream("/fixtures/protocol-log-deploy.ndjson"))
          .bufferedReader()
          .readLines()
          .map { gson.fromJson(it, JsonObject::class.java) }
          .filter { it.get("dir").asString == "send" }
          .map { it.get("line").asString }

  @Test
  fun `the companion understands a real deploy`() {
    val order = CopyOnWriteArrayList<String>()
    val pushes = CopyOnWriteArrayList<Pair<HostPushFilesRequest, Int>>()
    val refreshes = CopyOnWriteArrayList<HostWorldRefreshRequest>()
    val loads = CopyOnWriteArrayList<HostLoadRequest>()
    val pulls = CopyOnWriteArrayList<HostPullDeltaRequest>()
    val server =
        CompanionSocketServer(
            Logger.getLogger("replay"),
            tokenProvider = { "scrubbed" },
            messages =
                CompanionMessages(
                    onPushFiles = { request, files ->
                      order += "push"
                      pushes += request to files.readBytes().size
                    },
                    onWorldRefresh = {
                      order += "refresh"
                      refreshes += it
                    },
                    onLoad = {
                      order += "load"
                      loads += it
                    },
                    onDeployComplete = { order += "complete" },
                    onPullDelta = {
                      order += "pull"
                      pulls += it
                    },
                ),
            port = freePort(),
        )
    server.use {
      Socket(InetAddress.getLoopbackAddress(), server.start()).use { socket ->
        for (line in capturedSends()) {
          val message = gson.fromJson(line, JsonObject::class.java)
          val payload = message.get("payload")?.asInt ?: 0
          if (message.has("protocolVersion")) {
            message.addProperty("protocolVersion", CompanionSocketServer.PROTOCOL_VERSION)
          }
          socket.outputStream.write("$message\n".toByteArray() + ByteArray(payload))
        }
        val deadline = System.currentTimeMillis() + 5_000
        while (pulls.size < 2 && System.currentTimeMillis() < deadline) Thread.sleep(10)
      }
    }

    assertEquals(listOf("push", "refresh", "load", "complete", "pull", "pull"), order.toList())
    val (push, size) = pushes.single()
    assertEquals("world" to "LiveTest", push.worldName to push.pluginName)
    assertEquals(1_240, size)
    assertEquals(mapOf("level-type" to "minecraft:flat"), refreshes.single().generation)
    assertEquals("/srv/server/.propel-dev/build/plugin.jar", loads.single().jarPath)
    assertEquals(setOf("ops.json"), pulls[0].manifest.keys)
    assertEquals(35, pulls[1].manifest.size)
    assertTrue("plugins/LiveLibrary/config.yml" in pulls[1].manifest)
    val region = pulls[1].manifest.getValue("world/region/r.0.0.mca")
    assertTrue(region.size > 0 && region.crc32 > 0)
  }
}
