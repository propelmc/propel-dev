package dev.propelmc.cli.propel

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.ProtocolFamily
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.Channels
import java.nio.channels.SocketChannel

/**
 * [PropelTransport] over a Unix domain socket, which the JDK's HTTP client cannot use. One
 * connection per request, so that the end of the connection is always the end of the answer.
 */
internal class UnixTransport(private val target: PropelTarget.Unix) : PropelTransport {

  override fun send(request: TransportRequest): TransportResponse {
    val channel = SocketChannel.open(FAMILY)
    try {
      channel.connect(UnixDomainSocketAddress.of(target.socket))
      val watched =
          WatchedInputStream(
              Channels.newInputStream(channel),
              request.headerTimeoutMs,
              channel::close,
          )
      writeRequest(channel, request)
      val input = BufferedInputStream(watched)
      val head = HttpHead.read(input)
      watched.timeoutMs = request.idleTimeoutMs
      return TransportResponse(head.status, head.headers, head.body(request.method, input))
    } catch (@Suppress("TooGenericExceptionCaught") e: Exception) { // Rethrown: only to close.
      channel.close()
      throw e
    }
  }

  private fun writeRequest(channel: SocketChannel, request: TransportRequest) {
    val head = buildString {
      append("${request.method} ${request.path} HTTP/1.1\r\n")
      append("Host: propel\r\n")
      append("Connection: close\r\n")
      for ((name, value) in request.headers) append("$name: $value\r\n")
      request.body?.let { append("Content-Length: ${it.length}\r\n") }
      append("\r\n")
    }
    val out = Channels.newOutputStream(channel)
    out.write(head.toByteArray())
    request.body?.open?.invoke()?.use { send(it, out) }
  }

  /** Only a failure to read [body] is one: see below for a failure to send it. */
  private fun send(body: InputStream, out: OutputStream) {
    val buffer = ByteArray(COPY_BUFFER)
    while (true) {
      val count = body.read(buffer)
      if (count < 0) return
      try {
        out.write(buffer, 0, count)
      } catch (_: IOException) {
        // A daemon may refuse a body before it has read all of it. Its answer says why, and if
        // there is none, reading that fails as well.
        return
      }
    }
  }

  override fun close() = Unit

  private companion object {
    val FAMILY: ProtocolFamily = StandardProtocolFamily.UNIX
    const val COPY_BUFFER = 1 shl 16
  }
}

/** An HTTP/1.1 answer's status line and headers. */
internal class HttpHead(val status: Int, val headers: Map<String, String>) {

  /** The answer's body in [input], which is positioned right after the head. Closes [input]. */
  fun body(method: String, input: InputStream): InputStream =
      when {
        method == "HEAD" || status == NO_CONTENT || status == NOT_MODIFIED -> LengthStream(input, 0)
        headers["transfer-encoding"]?.contains("chunked", ignoreCase = true) == true ->
            ChunkedStream(input)
        "content-length" in headers ->
            LengthStream(
                input,
                headers["content-length"]?.toLongOrNull()?.takeIf { it >= 0 }
                    ?: throw IOException("invalid Content-Length"),
            )
        else -> input // It ends with the connection.
      }

  companion object {
    private const val NO_CONTENT = 204
    private const val NOT_MODIFIED = 304
    private const val MAX_LINE = 16 * 1024
    private const val MAX_HEADERS = 200
    private val STATUS_LINE = Regex("""HTTP/1\.[01] (\d{3})(?: .*)?""")

    fun read(input: InputStream): HttpHead {
      val status =
          STATUS_LINE.matchEntire(readLine(input))?.groupValues?.get(1)?.toInt()
              ?: throw IOException("not an HTTP answer")
      val headers = mutableMapOf<String, String>()
      while (true) {
        val line = readLine(input)
        if (line.isEmpty()) return HttpHead(status, headers)
        if (headers.size == MAX_HEADERS) throw IOException("too many headers")
        headers.merge(nameIn(line), line.substringAfter(':').trim()) { a, b -> "$a, $b" }
      }
    }

    private fun nameIn(header: String): String =
        header.substringBefore(':', "").trim().lowercase().ifEmpty {
          throw IOException("malformed header")
        }

    /** One line without its end, however it ends. */
    fun readLine(input: InputStream): String {
      val line = ByteArrayOutputStream()
      while (true) {
        when (val byte = input.read()) {
          -1 -> throw EOFException("the connection ended early")
          '\n'.code -> return line.toString(Charsets.ISO_8859_1).removeSuffix("\r")
          else -> line.write(byte)
        }
        if (line.size() > MAX_LINE) throw IOException("header line too long")
      }
    }
  }
}

/** A body of [remaining] bytes. One that ends sooner was cut off, and says so. */
private class LengthStream(private val input: InputStream, private var remaining: Long) :
    BodyStream(input) {
  override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
    if (length == 0) return 0
    if (remaining == 0L) return -1
    val count = input.read(buffer, offset, minOf(length.toLong(), remaining).toInt())
    if (count < 0) throw EOFException("the connection ended early")
    remaining -= count
    return count
  }
}

/** A body in chunks, each after a line with its size. */
private class ChunkedStream(private val input: InputStream) : BodyStream(input) {
  private var remaining = 0L
  private var started = false
  private var ended = false

  override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
    if (length == 0) return 0
    if (remaining == 0L && !ended) nextChunk()
    if (ended) return -1
    val count = input.read(buffer, offset, minOf(length.toLong(), remaining).toInt())
    if (count < 0) throw EOFException("the connection ended early")
    remaining -= count
    return count
  }

  private fun nextChunk() {
    if (started && HttpHead.readLine(input).isNotEmpty()) throw IOException("malformed chunk")
    started = true
    remaining =
        HttpHead.readLine(input).substringBefore(';').trim().toLongOrNull(HEX)?.takeIf { it >= 0 }
            ?: throw IOException("malformed chunk size")
    if (remaining == 0L) {
      ended = true
      while (HttpHead.readLine(input).isNotEmpty()) Unit // Trailers, which nobody needs.
    }
  }

  private companion object {
    const val HEX = 16
  }
}

/** What both kinds of body share: reading one byte, and closing the connection. */
private abstract class BodyStream(private val connection: InputStream) : InputStream() {
  override fun read(): Int {
    val one = ByteArray(1)
    return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and BYTE
  }

  override fun close() = connection.close()

  private companion object {
    const val BYTE = 0xff
  }
}
