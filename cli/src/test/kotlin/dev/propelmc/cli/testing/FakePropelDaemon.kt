package dev.propelmc.cli.testing

import dev.propelmc.cli.propel.PropelTarget
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.Channels
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList

/**
 * A daemon that answers with what [answer] says, over real TCP or a real Unix socket. It speaks
 * HTTP at the level of bytes, because the answers are ones captured from Propel.
 */
internal class FakePropelDaemon
private constructor(
    private val server: ServerSocketChannel,
    val target: PropelTarget,
    private val answer: (Request) -> Reply,
) : AutoCloseable {

  class Request(
      val method: String,
      val path: String,
      val headers: Map<String, String>,
      val body: ByteArray,
  ) {
    val text: String
      get() = body.decodeToString()

    override fun toString() = "$method $path"
  }

  /** Writes a whole answer, head included. */
  fun interface Reply {
    fun writeTo(out: OutputStream)
  }

  val requests = CopyOnWriteArrayList<Request>()
  private val connections = CopyOnWriteArrayList<SocketChannel>()

  private val acceptor =
      Thread(::accept, "fake-propel-accept").apply {
        isDaemon = true
        start()
      }

  private fun accept() {
    while (true) {
      val connection =
          try {
            server.accept()
          } catch (_: IOException) {
            return
          }
      connections += connection
      Thread({ serve(connection) }, "fake-propel-connection").apply {
        isDaemon = true
        start()
      }
    }
  }

  private fun serve(connection: SocketChannel) {
    try {
      connection.use {
        val request = readRequest(Channels.newInputStream(it)) ?: return
        requests += request
        answer(request).writeTo(Channels.newOutputStream(it))
      }
    } catch (_: IOException) {
      // The client left, as some tests have it do.
    }
  }

  private fun readRequest(input: InputStream): Request? {
    val head = ByteArrayOutputStream()
    while (!head.toString(Charsets.ISO_8859_1).endsWith("\r\n\r\n")) {
      val byte = input.read()
      if (byte < 0) return null
      head.write(byte)
    }
    val lines = head.toString(Charsets.ISO_8859_1).trimEnd().lines()
    val (method, path) = lines.first().split(' ')
    val headers =
        lines.drop(1).associate {
          it.substringBefore(':').lowercase() to it.substringAfter(':').trim()
        }
    val body = input.readNBytes(headers["content-length"]?.toInt() ?: 0)
    return Request(method, path, headers, body)
  }

  /** Drops every connection, as a daemon that crashes does. */
  fun dropConnections() = connections.forEach { it.close() }

  override fun close() {
    server.close()
    dropConnections()
    acceptor.join(1_000)
    (target as? PropelTarget.Unix)?.let { Files.deleteIfExists(it.socket) }
  }

  companion object {
    fun tcp(answer: (Request) -> Reply): FakePropelDaemon {
      val server = ServerSocketChannel.open()
      server.bind(InetSocketAddress(InetAddress.getLoopbackAddress(), 0))
      val port = (server.localAddress as InetSocketAddress).port
      return FakePropelDaemon(server, PropelTarget.Tcp("127.0.0.1", port), answer)
    }

    /** In the temporary directory, and with a short name: a socket's path has to be short. */
    fun unix(answer: (Request) -> Reply): FakePropelDaemon {
      val socket: Path = Files.createTempFile("p", ".sock")
      Files.delete(socket)
      val server = ServerSocketChannel.open(StandardProtocolFamily.UNIX)
      server.bind(UnixDomainSocketAddress.of(socket))
      return FakePropelDaemon(server, PropelTarget.Unix(socket), answer)
    }

    fun fixture(name: String): String =
        checkNotNull(FakePropelDaemon::class.java.getResource("/fixtures/propel/$name")) {
              "no fixture $name"
            }
            .readText()

    /** A captured answer whose head was captured with it. */
    fun recorded(name: String) = Reply { out ->
      val (head, body) = fixture(name).replace("\r\n", "\n").split("\n\n", limit = 2)
      // One request per connection, which the captured daemon did not say.
      out.write(head.replace("\n", "\r\n").toByteArray())
      out.write("\r\nconnection: close\r\n\r\n".toByteArray())
      out.write(body.toByteArray())
    }

    fun json(body: String, status: Int = 200) =
        raw(body.toByteArray(), status, "content-type: application/json")

    fun raw(body: ByteArray, status: Int = 200, vararg headers: String) = Reply { out ->
      out.write(head(status, "content-length: ${body.size}", *headers).toByteArray())
      out.write(body)
    }

    /** Streams what [write] writes, each write a chunk, as Propel sends its NDJSON. */
    fun ndjson(write: ((String) -> Unit) -> Unit) = Reply { out ->
      out.write(
          head(200, "transfer-encoding: chunked", "content-type: application/x-ndjson")
              .toByteArray()
      )
      out.flush()
      write { text ->
        val bytes = text.toByteArray()
        out.write("${bytes.size.toString(16)}\r\n".toByteArray())
        out.write(bytes)
        out.write("\r\n".toByteArray())
        out.flush()
      }
      out.write("0\r\n\r\n".toByteArray())
    }

    fun head(status: Int, vararg headers: String, api: String? = "1"): String =
        listOfNotNull("HTTP/1.1 $status X", api?.let { "propel-api: $it" }, "connection: close")
            .plus(headers)
            .joinToString("\r\n", postfix = "\r\n\r\n")
  }
}
