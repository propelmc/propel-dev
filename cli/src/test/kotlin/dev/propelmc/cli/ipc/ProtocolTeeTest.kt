package dev.propelmc.cli.ipc

import com.google.gson.Gson
import com.google.gson.JsonObject
import java.io.File
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/**
 * Tee contract: every record appends one NDJSON entry preserving the raw message line verbatim —
 * the byte-faithfulness is what makes the log replayable through [CompanionWire.decode] in protocol
 * tests.
 */
class ProtocolTeeTest {

  @TempDir lateinit var tempDir: File

  private val log by lazy { File(tempDir, "protocol-log.ndjson") }

  private val gson = Gson()

  private fun entries(): List<JsonObject> =
      log.readLines().filter { it.isNotBlank() }.map { gson.fromJson(it, JsonObject::class.java) }

  @Test
  fun `records direction, timestamp, and the raw line verbatim`() {
    val tee = ProtocolTee(log)
    val raw = """{"type":"status","state":"building"}"""

    val before = System.currentTimeMillis()
    tee.record(ProtocolTee.SEND, raw)
    val after = System.currentTimeMillis()

    val entry = entries().single()
    assertEquals("send", entry.get("dir").asString)
    assertEquals(raw, entry.get("line").asString, "the raw line must be preserved byte-for-byte")
    val at = entry.get("at").asLong
    assertTrue(at in before..after, "timestamp must be the record time")
  }

  @Test
  fun `appends entries in order across directions`() {
    val tee = ProtocolTee(log)
    tee.record(ProtocolTee.SEND, """{"type":"hello"}""")
    tee.record(ProtocolTee.RECV, """{"type":"welcome"}""")
    tee.record(ProtocolTee.RECV, """{"type":"ready"}""")

    val recorded = entries().map { it.get("dir").asString to it.get("line").asString }
    assertEquals(
        listOf(
            "send" to """{"type":"hello"}""",
            "recv" to """{"type":"welcome"}""",
            "recv" to """{"type":"ready"}""",
        ),
        recorded,
    )
  }

  @Test
  fun `recorded lines survive a decode round-trip`() {
    val tee = ProtocolTee(log)
    tee.record(ProtocolTee.RECV, """{"type":"report","requestId":"r1","status":"ok"}""")

    val replayed = CompanionWire.decode(entries().single().get("line").asString)
    val report = (replayed as CompanionEvent.Report).report
    assertEquals("r1", report.requestId)
  }

  @Test
  fun `creates the parent directory on first record`() {
    val nested = File(tempDir, "nested/session/protocol-log.ndjson")
    ProtocolTee(nested).record(ProtocolTee.SEND, "{}")
    assertTrue(nested.isFile)
  }

  @Test
  fun `an unwritable target is swallowed so forensics can never break the protocol`() {
    // A FILE where the log's directory should be makes the append fail.
    val notADirectory = File(tempDir, "bogus").apply { writeText("a file") }
    ProtocolTee(File(notADirectory, "protocol-log.ndjson"))
        .record(ProtocolTee.SEND, "{}") // must not throw
  }
}
