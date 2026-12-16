package dev.propelmc.cli.ipc

import com.google.gson.Gson
import com.google.gson.JsonObject
import java.io.ByteArrayOutputStream
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Replays what a real companion answered in a deploy to Paper 26.3 at protocol 8,
 * `fixtures/protocol-log-deploy.ndjson`. Only its token was replaced. A log has no payloads, so
 * zeros of the same length stand in for them. The companion's twin replays the other direction.
 */
class DeployReplayTest {

  private val gson = Gson()

  private val received: List<String> =
      checkNotNull(javaClass.getResourceAsStream("/fixtures/protocol-log-deploy.ndjson"))
          .bufferedReader()
          .readLines()
          .map { gson.fromJson(it, JsonObject::class.java) }
          .filter { it.get("dir").asString == "recv" }
          .map { it.get("line").asString }

  @Test
  fun `the CLI understands the answers to a real deploy`() {
    val wire = ByteArrayOutputStream()
    for (line in received) {
      wire.write("$line\n".toByteArray())
      wire.write(ByteArray(CompanionWire.parse(line)!!.get("payload")?.asInt ?: 0))
    }
    val reader = FrameReader(wire.toByteArray().inputStream(), CompanionWire::parse)
    val bundles = mutableMapOf<String, Int>()
    val events = mutableListOf<CompanionEvent>()
    while (true) {
      val event = CompanionWire.decode(reader.read()?.message ?: break)!!
      events += event
      if (event is CompanionEvent.Delta) {
        val id = event.header.requestId
        bundles[id] = ChunkInputStream(id, reader::read) { error("nothing else") }.readBytes().size
      }
    }

    val welcome = assertInstanceOf(CompanionEvent.Welcome::class.java, events.first())
    // Version 9 only adds messages, none of which is in this session.
    assertEquals(8, welcome.protocolVersion)
    assertTrue(welcome.serverReady)
    assertEquals(listOf("LiveLibrary"), welcome.dependencies)
    val pushed = events.filterIsInstance<CompanionEvent.PushReport>().single().report
    assertEquals(TransferStatus.OK, pushed.status)
    assertEquals(2 to 1_162L, pushed.files to pushed.bytes)
    val world = events.filterIsInstance<CompanionEvent.WorldOpReport>().single().report
    assertEquals(WorldOp.REFRESH to WorldOpStatus.OK, world.op to world.status)
    val load = events.filterIsInstance<CompanionEvent.Report>().single().report
    assertEquals(LoadStatus.OK, load.status)
    val deltas = events.filterIsInstance<CompanionEvent.Delta>().map { it.header }
    assertEquals(listOf(35, 5), deltas.map { it.changed })
    assertEquals(listOf(385_243, 663), bundles.values.toList())
  }
}
