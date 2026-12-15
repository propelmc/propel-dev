package dev.propelmc.companion.testing

import com.sun.net.httpserver.HttpServer
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger

/** Propel's metadata service, with the answers it gives inside a guest. */
internal class FakeMetadataService(port: Int = 0) : AutoCloseable {
  @Volatile var body = "{}"
  @Volatile var version: String? = "0"
  @Volatile var status = 200
  @Volatile var delayMs = 0L
  val requests = AtomicInteger()

  private val server =
      HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), port), 0)

  val url: String
    get() = "http://127.0.0.1:${server.address.port}"

  init {
    server.createContext("/v1/metadata") { exchange ->
      requests.incrementAndGet()
      if (delayMs > 0) Thread.sleep(delayMs)
      exchange.use {
        val bytes = body.toByteArray()
        version?.let { exchange.responseHeaders.add("Propel-Metadata-Version", it) }
        exchange.sendResponseHeaders(status, bytes.size.toLong())
        exchange.responseBody.write(bytes)
      }
    }
    server.start()
  }

  fun publish(version: Long, token: String? = "secret", pending: Boolean = false) {
    val tokenField = token?.let { "\"dev_token\":\"$it\"," }.orEmpty()
    body = """{$tokenField"dev_world":"world","deploy_pending":$pending}"""
    this.version = "$version"
  }

  override fun close() = server.stop(0)
}
