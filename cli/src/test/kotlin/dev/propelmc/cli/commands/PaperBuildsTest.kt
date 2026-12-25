package dev.propelmc.cli.commands

import com.sun.net.httpserver.HttpServer
import java.io.IOException
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/** Against a PaperMC on this machine. */
class PaperBuildsTest {

  private val asked = mutableListOf<String>()
  private var answer = 200 to "[]"
  private val hangs = CountDownLatch(1)
  private var isSlow = false
  private val service =
      HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
        createContext("/v3") { exchange ->
          asked += "${exchange.requestURI} ${exchange.requestHeaders.getFirst("User-Agent")}"
          if (answer.first == 0) hangs.await()
          val body = answer.second.toByteArray()
          exchange.sendResponseHeaders(answer.first, body.size.toLong())
          exchange.responseBody.use { if (isSlow) drip(body, it) else it.write(body) }
        }
        start()
      }

  /** One byte a second. */
  private fun drip(body: ByteArray, out: OutputStream) {
    for (byte in body) {
      out.write(byte.toInt())
      out.flush()
      if (hangs.await(1, TimeUnit.SECONDS)) return
    }
  }

  private val url = "http://127.0.0.1:${service.address.port}/v3"
  private val builds = PaperBuilds(url)

  @AfterEach
  fun stop() {
    hangs.countDown()
    service.stop(0)
  }

  private fun problem(status: Int, body: String, builds: PaperBuilds = this.builds): String {
    answer = status to body
    return assertThrows<IOException> { builds.newest("paper", "26.3") }.message.orEmpty()
  }

  @Test
  fun `the newest stable build is the one with the highest number`() {
    answer = 200 to """[{"id":127,"channel":"STABLE"},{"id":133},{"id":40}]"""
    assertEquals(133, builds.newest("folia", "1.21.11"))
    val (path, program) = asked.single().split(" ", limit = 2)
    assertEquals("/v3/projects/folia/versions/1.21.11/builds?channel=STABLE", path)
    assertTrue(program.startsWith("propel-dev/dev ("), program)
  }

  @Test
  fun `whatever else comes is a reason`() {
    assertEquals("PaperMC has no Paper 26.3", problem(404, """{"error":"version_not_found"}"""))
    assertEquals("PaperMC has only experimental builds of Paper 26.3 so far", problem(200, "[]"))
    assertEquals("papermc.io, which knows them, says 503", problem(503, ""))
    for (body in listOf("<html>", "{}", "[1]", """[{"name":1}]""", "")) {
      assertEquals("papermc.io, which knows them, gave no list", problem(200, body), body)
    }
  }

  @Test
  fun `nobody waits long for it`() {
    val hurried = PaperBuilds(url, Duration.ofMillis(300))
    val slow = "papermc.io, which knows them, took too long"
    assertEquals(slow, problem(0, "", hurried))
    isSlow = true
    assertTimeoutPreemptively(Duration.ofSeconds(5)) {
      assertEquals(slow, problem(200, " ".repeat(60), hurried), "it had begun to answer")
    }
    hangs.countDown()
    service.stop(0)
    assertEquals("papermc.io, which knows them, was not reached", problem(200, "[]"))
  }
}
