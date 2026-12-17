package dev.propelmc.cli.propel

import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/** What `propel` hands over (its `dispatch.rs`), and where the runtime's program is. */
class PropelEnvironmentTest {

  @TempDir lateinit var temp: Path

  private fun environment(
      vararg variables: Pair<String, String>,
      os: String = "Linux",
      executable: (Path) -> Boolean = { Files.isRegularFile(it) },
      userHome: String? = null,
  ) = PropelEnvironment(variables.toMap()::get, os, executable, userHome)

  private fun engineIn(dir: String, name: String = "propel-engine"): Path =
      temp.resolve(dir).createDirectories().resolve(name).also { it.writeText("") }

  // ── The runtime's program ───────────────────────────────────────────

  @Test
  fun `PROPEL_ENGINE comes first, whatever is on the PATH`() {
    engineIn("bin")
    val environment =
        environment("PROPEL_ENGINE" to "/opt/engine", "PATH" to "${temp.resolve("bin")}")

    assertEquals(Path.of("/opt/engine"), environment.engine())
  }

  @Test
  fun `otherwise the first propel-engine in an absolute directory of the PATH`() {
    val second = engineIn("second")
    val path = listOf("", "relative", "${temp.resolve("first")}", "${temp.resolve("second")}")

    val environment = environment("PATH" to path.joinToString(":"))

    assertEquals(second, environment.engine())
  }

  @Test
  fun `one that cannot be run is passed over`() {
    engineIn("bin")

    val environment = environment("PATH" to "${temp.resolve("bin")}", executable = { false })

    assertNull(environment.engine())
  }

  @Test
  fun `Windows looks for propel-engine dot exe, in directories split by semicolons`() {
    val exe = engineIn("bin", "propel-engine.exe")
    engineIn("other")

    val environment =
        environment(
            "PATH" to "${temp.resolve("none")};\"${temp.resolve("bin")}\"",
            os = "Windows 11",
        )

    assertEquals(exe, environment.engine())
  }

  @Test
  fun `without either there is none`() {
    assertNull(environment().engine())
    assertNull(environment("PATH" to "/nowhere", "PROPEL_ENGINE" to "").engine())
  }

  // ── What propel hands over ─────────────────────────────────────────

  @Test
  fun `the flags of propel`() {
    val none = environment()
    assertFalse(none.json)
    assertFalse(none.quiet)
    assertEquals(0, none.verbose)

    val all =
        environment(
            "PROPEL_BIN" to "/home/u/.propel/bin/propel",
            "PROPEL_JSON" to "1",
            "PROPEL_QUIET" to "1",
            "PROPEL_VERBOSE" to "2",
        )
    assertTrue(all.json)
    assertTrue(all.quiet)
    assertEquals(2, all.verbose)

    val off = environment("PROPEL_JSON" to "0", "PROPEL_VERBOSE" to "lots")
    assertFalse(off.json)
    assertEquals(0, off.verbose)
    assertEquals(0, environment("PROPEL_VERBOSE" to "-3").verbose)
  }

  @Test
  fun `propel's directory is PROPEL_HOME, else where propel keeps it`() {
    assertEquals(Path.of("/data/propel"), environment("PROPEL_HOME" to "/data/propel").home())
    assertEquals(Path.of("/home/u/.propel"), environment(userHome = "/home/u").home())
    assertEquals(
        Path.of("D:/profile/AppData/Local/propel"),
        environment("LOCALAPPDATA" to "D:/profile/AppData/Local", os = "Windows 11").home(),
    )
    assertNull(environment(os = "Windows 11").home())
  }

  // ── A runtime the environment names ────────────────────────────────

  @Test
  fun `PROPEL_HOST with PROPEL_API_TOKEN needs nobody to ask`() {
    val direct =
        environment("PROPEL_HOST" to "http://10.0.0.2:7171", "PROPEL_API_TOKEN" to " secret\n")
            .direct()

    assertEquals(PropelTarget.Tcp("10.0.0.2", 7171) to "secret", direct)
  }

  @Test
  fun `a socket needs no token`() {
    val direct = environment("PROPEL_HOST" to "unix:/run/propel/propel.sock").direct()

    assertEquals(PropelTarget.Unix(Path.of("/run/propel/propel.sock")) to null, direct)
  }

  @Test
  fun `an address without a token, or none at all, is the runtime's to say`() {
    assertNull(environment("PROPEL_HOST" to "http://10.0.0.2:7171").direct())
    assertNull(environment("PROPEL_HOST" to "", "PROPEL_API_TOKEN" to "t").direct())
    assertEquals(
        "http://10.0.0.2:7171",
        environment("PROPEL_HOST" to "http://10.0.0.2:7171").explicitHost,
    )
  }

  @Test
  fun `a bad PROPEL_HOST is an error, not the default`() {
    assertThrows(InvalidPropelHostException::class.java) {
      environment("PROPEL_HOST" to "localhost").direct()
    }
  }

  // ── Tokens ──────────────────────────────────────────────────────────

  @Test
  fun `a token's file is read as it is now, without what editors add`() {
    val file = temp.resolve("api-token")
    file.writeText("\uFEFFmirrored\r\n")
    val environment = environment()

    assertEquals("mirrored", environment.readToken(file))
    file.writeText("rotated")
    assertEquals("rotated", environment.readToken(file))
    file.writeText("  \n")
    assertNull(environment.readToken(file))
  }

  @Test
  fun `a token's file that cannot be read is named, and nothing in it`() {
    val e =
        assertThrows(PropelUnreachableException::class.java) {
          environment().readToken(temp.resolve("none"))
        }

    assertTrue(e.message!!.contains("${temp.resolve("none")}"), e.message)
  }

  @Test
  fun `a blank PROPEL_API_TOKEN counts as none`() {
    assertNull(environment("PROPEL_API_TOKEN" to "  ").explicitToken())
  }

  @Test
  fun `a token with an embedded line break is refused without leaking its value`() {
    val secret = "super-secret-value\ninjected: header"
    val error =
        assertThrows(PropelUnreachableException::class.java) {
          environment("PROPEL_API_TOKEN" to secret).explicitToken()
        }
    assertFalse(error.message!!.contains("super-secret-value"), error.message)
  }

  @Test
  fun `a directory that no path can name is none`() {
    assertNull(environment("PROPEL_ENGINE" to "C:\\a\u0000b").engine())
  }
}
