package dev.propelmc.cli.propel

import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path

/**
 * A request's body: [length] bytes, which [open] starts over. It is read as it is sent, since a
 * blob can be too big to hold in memory.
 */
internal class RequestBody(val length: Long, val open: () -> InputStream) {
  companion object {
    fun of(bytes: ByteArray) = RequestBody(bytes.size.toLong()) { ByteArrayInputStream(bytes) }

    fun of(file: Path) = RequestBody(Files.size(file)) { Files.newInputStream(file) }
  }
}

/**
 * [headerTimeoutMs] bounds the wait for the answer's head: many calls answer when they are done.
 */
internal class TransportRequest(
    val method: String,
    /** The path with its query, already percent-encoded. */
    val path: String,
    val headers: Map<String, String>,
    val body: RequestBody?,
    val headerTimeoutMs: Long,
    /** How long the answer's body may send nothing before it counts as dead. */
    val idleTimeoutMs: Long,
)

/** An answer whose [body] is still arriving. Header names are lowercase. */
internal class TransportResponse(
    val status: Int,
    val headers: Map<String, String>,
    val body: InputStream,
) : AutoCloseable {
  override fun close() = body.close()
}

/**
 * One way to speak HTTP/1.1 to the daemon. [send] returns once the answer's head is there, and
 * throws an [IOException] when there is none. Interrupting the calling thread, or closing the
 * response, gives the request up, which is how Propel learns that a build is no longer wanted.
 */
internal interface PropelTransport : AutoCloseable {
  fun send(request: TransportRequest): TransportResponse

  companion object {
    const val CONNECT_TIMEOUT_MS = 10_000L

    fun to(target: PropelTarget): PropelTransport =
        when (target) {
          is PropelTarget.Tcp -> TcpTransport(target)
          is PropelTarget.Unix -> UnixTransport(target)
        }
  }
}
