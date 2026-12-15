package dev.propelmc.cli.propel

import java.io.EOFException
import java.io.IOException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

/** How [UnixTransport] reads an answer: the cases a well-behaved daemon never produces. */
class HttpHeadTest {

  private fun body(answer: String, method: String = "GET"): String {
    val input = answer.replace("\n", "\r\n").byteInputStream()
    return HttpHead.read(input).body(method, input).readBytes().decodeToString()
  }

  @Test
  fun `joins a repeated header`() {
    val head = HttpHead.read("HTTP/1.1 200\r\nA: 1\r\na:2\r\n\r\n".byteInputStream())

    assertEquals(200, head.status)
    assertEquals("1, 2", head.headers["a"])
  }

  @Test
  fun `a body without a length ends with the connection`() {
    assertEquals("all of it", body("HTTP/1.0 200 OK\n\nall of it"))
  }

  @Test
  fun `some answers never have a body`() {
    assertEquals("", body("HTTP/1.1 200 OK\nContent-Length: 5\n\n", method = "HEAD"))
    assertEquals("", body("HTTP/1.1 204 No Content\n\n"))
    assertEquals("", body("HTTP/1.1 304 Not Modified\n\n"))
  }

  @Test
  fun `puts chunks together and skips extensions and trailers`() {
    val answer =
        "HTTP/1.1 200 OK\nTransfer-Encoding: chunked\n\n3;x=y\nabc\nA\n0123456789\n0\nT: 1\n\n"

    assertEquals("abc0123456789", body(answer))
  }

  @Test
  fun `reads a chunked body byte by byte too`() {
    val input = "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n1\r\nÿ\r\n0\r\n\r\n"
    val stream = input.byteInputStream(Charsets.ISO_8859_1)
    val body = HttpHead.read(stream).body("GET", stream)

    assertEquals(0, body.read(ByteArray(0)))
    assertEquals(0xff, body.read())
    assertEquals(-1, body.read())
    assertEquals(-1, body.read())
  }

  @ParameterizedTest
  @ValueSource(
      strings =
          [
              "SSH-2.0-OpenSSH\n\n",
              "HTTP/1.1 200 OK\nno colon\n\n",
              "HTTP/1.1 200 OK\nContent-Length: many\n\n",
              "HTTP/1.1 200 OK\nContent-Length: -1\n\n",
              "HTTP/1.1 200 OK\nTransfer-Encoding: chunked\n\nxyz\n",
              "HTTP/1.1 200 OK\nTransfer-Encoding: chunked\n\n-1\n",
              "HTTP/1.1 200 OK\nTransfer-Encoding: chunked\n\n1\nab\n0\n\n",
          ]
  )
  fun `refuses what is not HTTP`(answer: String) {
    assertThrows(IOException::class.java) { body(answer) }
  }

  @ParameterizedTest
  @ValueSource(
      strings =
          [
              "HTTP/1.1 200 OK",
              "HTTP/1.1 200 OK\nContent-Length: 5\n\nab",
              "HTTP/1.1 200 OK\nTransfer-Encoding: chunked\n\n5\nab",
          ]
  )
  fun `an answer cut short is an error`(answer: String) {
    assertThrows(EOFException::class.java) { body(answer) }
  }

  @Test
  fun `limits the size of a head`() {
    val longLine = "HTTP/1.1 200 ${"x".repeat(20_000)}\n\n"
    val manyHeaders = "HTTP/1.1 200 OK\n" + (0..200).joinToString("") { "h$it: 1\n" } + "\n"

    assertEquals(
        "header line too long",
        assertThrows(IOException::class.java) { body(longLine) }.message,
    )
    assertEquals(
        "too many headers",
        assertThrows(IOException::class.java) { body(manyHeaders) }.message,
    )
  }
}
