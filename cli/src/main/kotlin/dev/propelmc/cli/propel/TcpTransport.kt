package dev.propelmc.cli.propel

import java.io.BufferedInputStream
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpRequest.BodyPublishers
import java.net.http.HttpResponse
import java.net.http.HttpResponse.BodyHandlers
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** [PropelTransport] over TCP, on the JDK's own client. */
internal class TcpTransport(private val target: PropelTarget.Tcp) : PropelTransport {

  private val client: HttpClient = run {
    shortenKeepAlive()
    HttpClient.newBuilder()
        .version(HttpClient.Version.HTTP_1_1)
        .connectTimeout(Duration.ofMillis(PropelTransport.CONNECT_TIMEOUT_MS))
        // The daemon is on this machine or at an address somebody typed; no proxy knows it better.
        .proxy(HttpClient.Builder.NO_PROXY)
        .build()
  }

  override fun send(request: TransportRequest): TransportResponse {
    val publisher =
        request.body
            ?.takeIf { it.length > 0 }
            ?.let { body ->
              BodyPublishers.fromPublisher(BodyPublishers.ofInputStream(body.open), body.length)
            } ?: BodyPublishers.noBody()
    val http =
        HttpRequest.newBuilder(URI.create("$target${request.path}"))
            .method(request.method, publisher)
            .apply { request.headers.forEach { (name, value) -> header(name, value) } }
            .build()
    // Not HttpRequest.timeout: from Java 26 on it also covers the body, and so would end a stream.
    val response = await(client.sendAsync(http, BodyHandlers.ofInputStream()), request)
    val body = response.body()
    val watched = WatchedInputStream(body, request.idleTimeoutMs, body::close)
    return TransportResponse(
        status = response.statusCode(),
        headers =
            response.headers().map().entries.associate { (name, values) ->
              name.lowercase() to values.joinToString(", ")
            },
        body = BufferedInputStream(watched),
    )
  }

  private fun await(
      answer: CompletableFuture<HttpResponse<InputStream>>,
      request: TransportRequest,
  ): HttpResponse<InputStream> =
      try {
        answer.get(request.headerTimeoutMs, TimeUnit.MILLISECONDS)
      } catch (e: ExecutionException) {
        throw e.cause as? IOException ?: IOException(e.cause?.message, e)
      } catch (e: TimeoutException) {
        answer.cancel(true)
        throw SocketTimeoutException("no answer within ${request.headerTimeoutMs} ms").apply {
          initCause(e)
        }
      } catch (e: InterruptedException) {
        answer.cancel(true)
        Thread.currentThread().interrupt()
        throw InterruptedIOException("interrupted").apply { initCause(e) }
      }

  override fun close() = client.shutdownNow()

  private companion object {
    const val KEEP_ALIVE = "jdk.httpclient.keepalive.timeout"

    /**
     * The daemon closes a connection that has been idle for 30 s, which is also as long as the JDK
     * keeps one for the next request. It reads the property once, so set it before the first
     * client.
     */
    fun shortenKeepAlive() {
      if (System.getProperty(KEEP_ALIVE) == null) System.setProperty(KEEP_ALIVE, "10")
    }
  }
}
