package dev.propelmc.companion

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

/** Twin of the CLI's `FramingTest`: both modules read and write the same bytes. */
class FramingTest {

  private fun parse(line: String): JsonObject? =
      runCatching { JsonParser.parseString(line) as? JsonObject }.getOrNull()

  private fun reader(bytes: ByteArray) =
      FrameReader(bytes.inputStream(), ::parse).apply { maxLine = 1_000 }

  private fun reader(text: String) = reader(text.toByteArray())

  /** Everything a transfer puts on the wire. */
  private fun wire(requestId: String, write: (java.io.OutputStream) -> Unit): ByteArray {
    val out = ByteArrayOutputStream()
    Chunks.send(
        requestId,
        { line, payload, length ->
          out.write("$line\n".toByteArray())
          out.write(payload, 0, length)
          true
        },
        write,
    )
    return out.toByteArray()
  }

  private fun chunks(reader: FrameReader, other: (Frame) -> Unit = {}) =
      ChunkInputStream("r", reader::read, other)

  // ── Messages ────────────────────────────────────────────────────────

  @Test
  fun `reads lines and the bytes between them`() {
    val reader = reader("{\"type\":\"a\"}\r\n{\"payload\":4}\n{\n}\nnot json\n\nlast é")

    assertEquals("{\"type\":\"a\"}", reader.read()?.line)
    assertArrayEquals("{\n}\n".toByteArray(), reader.read()?.payload)
    val garbage = reader.read()!!
    assertEquals("not json", garbage.line)
    assertNull(garbage.message)
    assertEquals("", reader.read()?.line)
    assertEquals("last é", reader.read()?.line)
    assertNull(reader.read())
  }

  @ParameterizedTest
  @ValueSource(strings = ["""{"payload":-1}""", """{"payload":2000000}"""])
  fun `a payload of an impossible size ends the connection`(line: String) {
    assertThrows(IOException::class.java) { reader("$line\n").read() }
  }

  @Test
  fun `a payload cut short ends the connection`() {
    assertThrows(EOFException::class.java) { reader("{\"payload\":5}\nabc").read() }
  }

  @Test
  fun `a payload that is no number is none`() {
    assertEquals(0, reader("{\"payload\":\"5\"}\n").read()?.payload?.size)
  }

  @Test
  fun `a line has a limit`() {
    assertThrows(IOException::class.java) { reader("x".repeat(1_001)).read() }
  }

  // ── Chunks ──────────────────────────────────────────────────────────

  @Test
  fun `a transfer of any size arrives as it was`() {
    for (size in listOf(0, 1, Chunks.SIZE, Chunks.SIZE + 1, 3 * Chunks.SIZE)) {
      val content = ByteArray(size) { (it * 31).toByte() }
      val wire = wire("r") { it.write(content) }

      assertArrayEquals(content, chunks(reader(wire)).readBytes(), "$size bytes")
    }
  }

  @Test
  fun `the last chunk says so`() {
    val wire = wire("r") { it.write(ByteArray(Chunks.SIZE) { 'x'.code.toByte() }) }

    val reader = reader(wire)
    val frame = reader.read()!!
    assertEquals(
        """{"type":"chunk","requestId":"r","payload":${Chunks.SIZE},"last":true}""",
        frame.line,
    )
    assertNull(reader.read())
  }

  @Test
  fun `other messages may come in between`() {
    val text =
        "{\"type\":\"chunk\",\"requestId\":\"r\",\"payload\":2}\nab" +
            "{\"type\":\"status\"}\n" +
            "{\"type\":\"chunk\",\"requestId\":\"other\",\"payload\":1}\n!" +
            "{\"type\":\"chunk\",\"requestId\":\"r\",\"payload\":1,\"last\":true}\nc" +
            "{\"type\":\"after\"}\n"
    val others = mutableListOf<String>()
    val reader = reader(text)
    val stream = chunks(reader) { others += it.message!!.get("type").asString }

    assertEquals('a'.code, stream.read())
    assertEquals("bc", stream.readBytes().decodeToString())
    assertEquals(-1, stream.read())
    assertEquals(0, stream.read(ByteArray(0)))
    assertEquals(listOf("status", "chunk"), others)
    assertEquals("{\"type\":\"after\"}", reader.read()?.line)
  }

  @Test
  fun `draining leaves the next message to be read`() {
    val wire =
        wire("r") { it.write(ByteArray(2 * Chunks.SIZE + 5)) } + "{\"next\":1}\n".toByteArray()
    val reader = reader(wire)
    val stream = chunks(reader)
    stream.read()

    stream.drain()
    stream.drain()

    assertEquals("{\"next\":1}", reader.read()?.line)
  }

  @Test
  fun `a sender that fails tells the receiver`() {
    val out = ByteArrayOutputStream()
    val e =
        assertThrows(IOException::class.java) {
          Chunks.send(
              "r",
              { line, payload, length ->
                out.write("$line\n".toByteArray())
                out.write(payload, 0, length)
                true
              },
          ) {
            it.write(1)
            throw IOException("the disk is gone")
          }
        }
    assertEquals("the disk is gone", e.message)

    val reader = reader(out.toByteArray() + "{\"next\":1}\n".toByteArray())
    val stream = chunks(reader)
    val failure = assertThrows(IOException::class.java) { stream.readBytes() }
    assertEquals("the other side broke off the transfer", failure.message)
    stream.drain() // Nothing is left to read, so the connection goes on.
    assertEquals("{\"next\":1}", reader.read()?.line)
  }

  @Test
  fun `a sender without a connection stops`() {
    val e =
        assertThrows(IOException::class.java) {
          Chunks.send("r", { _, _, _ -> false }) { it.write(ByteArray(2 * Chunks.SIZE)) }
        }

    assertEquals("the connection dropped", e.message)
  }

  @Test
  fun `a connection that ends during a transfer is an error`() {
    val wire = wire("r") { it.write(ByteArray(2 * Chunks.SIZE)) }
    val firstChunk = wire.copyOf(wire.size - Chunks.SIZE - 100)

    val e = assertThrows(IOException::class.java) { chunks(reader(firstChunk)).readBytes() }

    assertTrue(e is EOFException, "$e")
  }
}
