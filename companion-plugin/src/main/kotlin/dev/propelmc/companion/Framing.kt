package dev.propelmc.companion

import com.google.gson.JsonObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/*
 * Lines and bytes on one connection. Mirror of the CLI's `Framing.kt`.
 *
 * A message is a line of JSON. One with a `payload` is followed by that many raw bytes, and the
 * next line starts right after them. A transfer too long for one message is a row of `chunk`s:
 *
 *   {"type":"chunk","requestId":"…","payload":262144}
 *   {"type":"chunk","requestId":"…","payload":1234,"last":true}
 *   {"type":"chunk","requestId":"…","abort":true}      instead of the rest, when it went wrong
 *
 * Other messages may come between two chunks.
 */

/** One message. [message] is null when the line is no JSON object. */
internal class Frame(val line: String, val message: JsonObject?, val payload: ByteArray)

internal object Chunks {
  const val TYPE = "chunk"
  const val SIZE = 1 shl 18
  private val NOTHING = ByteArray(0)

  fun encode(requestId: String, payload: Int, last: Boolean = false, abort: Boolean = false) =
      JsonObject()
          .apply {
            addProperty("type", TYPE)
            addProperty("requestId", requestId)
            if (payload > 0) addProperty("payload", payload)
            if (last) addProperty("last", true)
            if (abort) addProperty("abort", true)
          }
          .toString()

  /**
   * Sends what [write] writes as the chunks of [requestId]. When [write] throws, the other side
   * hears that the rest is not coming, and the exception goes on to the caller.
   */
  fun send(requestId: String, frames: FrameSink, write: (OutputStream) -> Unit) {
    val out = ChunkStream(requestId, frames)
    var complete = false
    try {
      write(out)
      complete = true
    } finally {
      if (!complete) frames.send(encode(requestId, 0, abort = true), NOTHING, 0)
    }
    out.end()
  }

  private class ChunkStream(private val requestId: String, private val frames: FrameSink) :
      OutputStream() {
    private val buffer = ByteArray(SIZE)
    private var count = 0

    override fun write(byte: Int) = write(byteArrayOf(byte.toByte()))

    override fun write(bytes: ByteArray, offset: Int, length: Int) {
      var from = offset
      val end = offset + length
      while (from < end) {
        if (count == SIZE) emit(last = false)
        val part = minOf(SIZE - count, end - from)
        bytes.copyInto(buffer, count, from, from + part)
        count += part
        from += part
      }
    }

    fun end() = emit(last = true)

    private fun emit(last: Boolean) {
      if (!frames.send(encode(requestId, count, last), buffer, count)) {
        throw IOException("the connection dropped")
      }
      count = 0
    }
  }
}

/** Sends a line and the first [length] bytes of a payload as one; false without a connection. */
internal fun interface FrameSink {
  fun send(line: String, payload: ByteArray, length: Int): Boolean
}

/** Reads messages off a connection. */
internal class FrameReader(input: InputStream, private val parse: (String) -> JsonObject?) {
  /** The longest line to take. Small until the other side has shown who it is. */
  var maxLine = MAX_HELLO

  private val input = BufferedInputStream(input, BUFFER)

  /** The next message, or null when the connection has ended. */
  fun read(): Frame? {
    val line = readLine() ?: return null
    val message = parse(line)
    val length =
        message?.get("payload")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asInt
            ?: 0
    // Past this point nobody could tell lines from bytes any more, so the connection is over.
    if (length !in 0..MAX_PAYLOAD) throw IOException("a payload of $length bytes")
    val payload = input.readNBytes(length)
    if (payload.size < length) throw EOFException("the connection ended early")
    return Frame(line, message, payload)
  }

  private fun readLine(): String? {
    val line = ByteArrayOutputStream()
    while (true) {
      when (val byte = input.read()) {
        -1 -> return if (line.size() == 0) null else line.toString(Charsets.UTF_8)
        '\n'.code -> return line.toString(Charsets.UTF_8).removeSuffix("\r")
        else -> line.write(byte)
      }
      if (line.size() > maxLine) throw IOException("a message of more than $maxLine bytes")
    }
  }

  companion object {
    const val MAX_HELLO = 1 shl 12
    private const val BUFFER = 1 shl 16
    private const val MAX_PAYLOAD = 1 shl 20

    /** A world of a hundred thousand files has a manifest of some ten megabytes. */
    const val MAX_LINE = 1 shl 26
  }
}

/**
 * The chunks of [requestId] as one stream, read where the messages are read. Whatever else arrives
 * in between goes to [other], as if nobody were waiting for chunks.
 */
internal class ChunkInputStream(
    private val requestId: String,
    private val next: () -> Frame?,
    private val other: (Frame) -> Unit,
) : InputStream() {
  private var payload = ByteArray(0)
  private var position = 0
  private var ended = false
  private var aborted = false

  override fun read(): Int {
    val one = ByteArray(1)
    return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and BYTE
  }

  override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
    if (length == 0) return 0
    while (position == payload.size) {
      if (aborted) throw IOException("the other side broke off the transfer")
      if (ended) return -1
      nextChunk()
    }
    val count = minOf(length, payload.size - position)
    payload.copyInto(buffer, offset, position, position + count)
    position += count
    return count
  }

  private fun nextChunk() {
    val frame = next() ?: throw EOFException("the connection ended during a transfer")
    val message = frame.message
    if (message?.text("type") != Chunks.TYPE || message.text("requestId") != requestId) {
      other(frame)
      return
    }
    payload = frame.payload
    position = 0
    aborted = message.flag("abort")
    ended = aborted || message.flag("last")
  }

  /** Reads on to the last chunk, so that the next message is not taken for one. */
  fun drain() {
    while (!ended) nextChunk()
  }

  private fun JsonObject.text(name: String): String? =
      get(name)?.takeIf { it.isJsonPrimitive }?.asString

  private fun JsonObject.flag(name: String): Boolean =
      get(name)?.takeIf { it.isJsonPrimitive }?.asBoolean ?: false

  private companion object {
    const val BYTE = 0xff
  }
}
