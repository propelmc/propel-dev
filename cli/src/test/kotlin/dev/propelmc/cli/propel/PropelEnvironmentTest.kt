package dev.propelmc.cli.propel

import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/** Mirrors `client.rs` in Propel: which daemon, and which token, in which order. */
class PropelEnvironmentTest {

  @TempDir lateinit var temp: Path

  private fun environment(os: String, vararg variables: Pair<String, String>) =
      PropelEnvironment(variables.toMap()::get, os, systemHome = temp.resolve("system"))

  private fun token(dir: String, text: String): Path {
    val home = temp.resolve(dir).createDirectories()
    home.resolve("api-token").writeText(text)
    return home
  }

  // ── Target ──────────────────────────────────────────────────────────

  @Test
  fun `macOS and Windows reach the daemon over the loopback`() {
    val loopback = PropelTarget.Tcp("127.0.0.1", 7171)

    assertEquals(loopback, environment("Mac OS X").target())
    assertEquals(loopback, environment("Windows 11").target())
  }

  @Test
  fun `Linux uses the daemon's socket, wherever its run directory is`() {
    assertEquals(
        PropelTarget.Unix(Path.of("/run/propel/propel.sock")),
        environment("Linux").target(),
    )
    assertEquals(
        PropelTarget.Unix(Path.of("/tmp/run/propel.sock")),
        environment("Linux", "PROPEL_RUN_DIR" to "/tmp/run").target(),
    )
  }

  @Test
  fun `PROPEL_HOST decides everywhere, unless it is empty`() {
    val explicit = environment("Linux", "PROPEL_HOST" to "http://10.0.0.2:7171")

    assertEquals(PropelTarget.Tcp("10.0.0.2", 7171), explicit.target())
    assertEquals("http://10.0.0.2:7171", explicit.explicitHost)

    val empty = environment("Mac OS X", "PROPEL_HOST" to "")
    assertEquals(PropelTarget.Tcp("127.0.0.1", 7171), empty.target())
    assertNull(empty.explicitHost)
  }

  @Test
  fun `a bad PROPEL_HOST is an error, not the default`() {
    assertThrows(InvalidPropelHostException::class.java) {
      environment("Mac OS X", "PROPEL_HOST" to "localhost").target()
    }
  }

  @Test
  fun `PROPEL_BIN names the executable`() {
    assertEquals("propel", environment("Linux").propelBin)
    assertEquals("/opt/propel", environment("Linux", "PROPEL_BIN" to "/opt/propel").propelBin)
  }

  // ── Token ───────────────────────────────────────────────────────────

  @Test
  fun `PROPEL_API_TOKEN comes before every file`() {
    val home = token("home", "from-file")

    val environment =
        environment("Linux", "PROPEL_API_TOKEN" to " from-env\n", "PROPEL_HOME" to "$home")

    assertEquals("from-env", environment.token())
  }

  @Test
  fun `a blank PROPEL_API_TOKEN counts as none`() {
    val home = token("home", "from-file")

    val environment = environment("Linux", "PROPEL_API_TOKEN" to "  ", "PROPEL_HOME" to "$home")

    assertEquals("from-file", environment.token())
  }

  @Test
  fun `macOS reads the copy in the home directory`() {
    token("user/.propel", "mirrored\n")

    assertEquals("mirrored", environment("Mac OS X", "HOME" to "${temp.resolve("user")}").token())
  }

  @Test
  fun `Windows reads the copy in the local application data`() {
    token("local/propel", "﻿mirrored\r\n")
    token("user/AppData/Local/propel", "profile")

    val local = environment("Windows 11", "LOCALAPPDATA" to "${temp.resolve("local")}")
    val profile = environment("Windows 11", "USERPROFILE" to "${temp.resolve("user")}")

    assertEquals("mirrored", local.token())
    assertEquals("profile", profile.token())
  }

  @Test
  fun `PROPEL_HOME comes before the user's directory, and that before the system's`() {
    token("custom", "custom")
    token("user/.propel", "user")
    token("system", "system")
    val user = "HOME" to "${temp.resolve("user")}"

    assertEquals(
        "custom",
        environment("Linux", user, "PROPEL_HOME" to "${temp.resolve("custom")}").token(),
    )
    assertEquals(
        "user",
        environment("Mac OS X", user, "PROPEL_HOME" to "${temp.resolve("none")}").token(),
    )
    assertEquals("system", environment("Linux").token())
  }

  @Test
  fun `the first file there is decides, even when it is empty`() {
    token("custom", "\n")
    token("system", "system")

    assertNull(environment("Linux", "PROPEL_HOME" to "${temp.resolve("custom")}").token())
  }

  @Test
  fun `there may be no token at all`() {
    assertNull(environment("Linux").token())
    assertNull(environment("Windows 11").token())
  }

  @Test
  fun `a directory in the token's place is passed over`() {
    Files.createDirectories(temp.resolve("custom/api-token"))
    token("system", "system")

    assertEquals(
        "system",
        environment("Linux", "PROPEL_HOME" to "${temp.resolve("custom")}").token(),
    )
  }

  @Test
  fun `a token with an embedded line break is refused without leaking its value`() {
    val secret = "super-secret-value\ninjected: header"
    val error =
        org.junit.jupiter.api.Assertions.assertThrows(PropelProtocolException::class.java) {
          environment("Linux", "PROPEL_API_TOKEN" to secret).token()
        }
    org.junit.jupiter.api.Assertions.assertFalse(
        error.message!!.contains("super-secret-value"),
        error.message,
    )
  }
}
