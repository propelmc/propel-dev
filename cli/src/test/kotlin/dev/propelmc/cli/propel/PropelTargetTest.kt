package dev.propelmc.cli.propel

import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

class PropelTargetTest {

  @Test
  fun `reads a TCP address`() {
    assertEquals(PropelTarget.Tcp("127.0.0.1", 7171), PropelTarget.parse("http://127.0.0.1:7171"))
    assertEquals(PropelTarget.Tcp("build.lan", 80), PropelTarget.parse("http://build.lan:80//"))
  }

  @Test
  fun `reads an IPv6 address and prints it with its brackets`() {
    val target = PropelTarget.parse("http://[::1]:7171/")

    assertEquals(PropelTarget.Tcp("::1", 7171), target)
    assertEquals("http://[::1]:7171", target.toString())
  }

  @Test
  fun `reads a Unix socket`() {
    val target = PropelTarget.parse("unix:/run/propel/propel.sock")

    assertEquals(PropelTarget.Unix(Path.of("/run/propel/propel.sock")), target)
    assertEquals("unix:/run/propel/propel.sock", target.toString())
  }

  @ParameterizedTest
  @ValueSource(
      strings =
          [
              "",
              "unix:",
              "127.0.0.1:7171",
              "https://127.0.0.1:7171",
              "http://127.0.0.1",
              "http://:7171",
              "http://127.0.0.1:0",
              "http://127.0.0.1:65536",
              "http://127.0.0.1:x",
              "http://127.0.0.1/api:7171",
              "http://my_host:7171",
              "http://my host:7171",
          ]
  )
  fun `refuses anything else and says what would do`(text: String) {
    val e = assertThrows(InvalidPropelHostException::class.java) { PropelTarget.parse(text) }

    assertEquals("PROPEL_HOST is \"$text\": use unix:PATH or http://HOST:PORT", e.message)
  }
}
