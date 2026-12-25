package dev.propelmc.cli.propel

import dev.propelmc.cli.testing.FakePropelDaemon
import dev.propelmc.cli.testing.FakePropelDaemon.Companion.fixture
import dev.propelmc.cli.testing.FakePropelDaemon.Companion.json
import dev.propelmc.cli.testing.FakePropelDaemon.Companion.recorded
import dev.propelmc.cli.util.Processes
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/**
 * `propel-engine connect --json` and what comes of it. Its answers are a real one of a Linux
 * runtime from before `features` (`connect-linux-before-features.json`), the one `docs/api-v1.md`
 * shows of a Firecracker runtime over TCP, and a real error.
 *
 * No released runtime says `features` yet, so `health-firecracker.json` and `health-gvisor.json`
 * are a real `GET /v1/health` of 0.1.0 (`health.json`) with what `Supervisor::health` of
 * `propelmc/engine` adds to it now (`features`, `busy`) and, for gVisor, what it says in place of
 * Firecracker's (`assets.gvisor`, `memfd`, no hugepages). Captures of the first release that has
 * them replace all three.
 */
class PropelConnectionTest {

  @TempDir lateinit var temp: Path

  private val commands = mutableListOf<List<String>>()

  private fun environment(vararg variables: Pair<String, String>) =
      PropelEnvironment((mapOf("PROPEL_ENGINE" to "/opt/propel-engine") + variables)::get, "Linux")

  /** `connect --json` that answers [output], pointed at [target] and [tokenFile]. */
  private fun connects(
      target: PropelTarget,
      tokenFile: Path? = null,
      output: String = fixture("connect-firecracker.json"),
  ): (List<String>, (String) -> Unit) -> Processes.Result = { command, onLine ->
    commands += command
    onLine("Starting the VM…")
    val answer =
        output
            .replace("http://127.0.0.1:7171", "$target")
            .replace("unix:/run/propel/propel.sock", "$target")
            .replace(
                "\"/var/lib/propel/api-token\"",
                tokenFile?.let { "\"${it.toString().replace("\\", "\\\\")}\"" } ?: "null",
            )
    Processes.Result(0, answer, "Starting the VM…\n")
  }

  private fun failing(exitCode: Int, errorOutput: String) =
      { command: List<String>, _: (String) -> Unit ->
        commands += command
        Processes.Result(exitCode, "", errorOutput)
      }

  private fun health(name: String = "health-firecracker.json") = { _: FakePropelDaemon.Request ->
    json(fixture(name))
  }

  // ── Where it is ─────────────────────────────────────────────────────

  @Test
  fun `asks the runtime where it is, and hears it wake`() {
    val token = temp.resolve("api-token").also { Files.writeString(it, "fresh\n") }
    FakePropelDaemon.tcp(health()).use { daemon ->
      val heard = mutableListOf<String>()
      val connection = PropelConnection(environment(), connects(daemon.target, token))

      connection.open(heard::add).close()

      assertEquals(listOf(listOf("/opt/propel-engine", "connect", "--json")), commands)
      assertEquals(listOf("Starting the VM…"), heard)
      assertEquals("Bearer fresh", daemon.requests.single().headers["authorization"])
    }
  }

  @Test
  fun `asks once a session, and reads the token for every client`() {
    val token = temp.resolve("api-token").also { Files.writeString(it, "one") }
    FakePropelDaemon.tcp(health()).use { daemon ->
      val connection = PropelConnection(environment(), connects(daemon.target, token))

      connection.open().close()
      Files.writeString(token, "two")
      connection.open().close()

      assertEquals(1, commands.size)
      assertEquals(
          listOf("Bearer one", "Bearer two"),
          daemon.requests.map { it.headers["authorization"] },
      )
    }
  }

  @Test
  fun `a socket needs no token, and PROPEL_API_TOKEN comes before the file`() {
    FakePropelDaemon.unix(health()).use { daemon ->
      val output = fixture("connect-linux-before-features.json").replace("\"features\":[]", ALL)
      PropelConnection(environment(), connects(daemon.target, output = output)).open().close()
      assertEquals(null, daemon.requests.single().headers["authorization"])

      PropelConnection(
              environment("PROPEL_API_TOKEN" to "from-env"),
              connects(daemon.target, output = output),
          )
          .open()
          .close()
      assertEquals("Bearer from-env", daemon.requests.last().headers["authorization"])
    }
  }

  @Test
  fun `asks again once the runtime is gone from where it was`() {
    val first = FakePropelDaemon.tcp(health())
    val second = FakePropelDaemon.tcp(health())
    second.use {
      var next = first.target
      val connection =
          PropelConnection(environment(), { command, onLine -> connects(next)(command, onLine) })
      connection.open().close()
      first.close()
      next = second.target

      connection.open().close()

      assertEquals(2, commands.size)
      assertEquals(1, second.requests.size)
    }
  }

  @Test
  fun `asks again for a token that is refused`() {
    val token = temp.resolve("api-token")
    val answer = { request: FakePropelDaemon.Request ->
      if (request.headers["authorization"] == "Bearer new") json(fixture("health-firecracker.json"))
      else recorded("error-unauthorized.http")
    }
    FakePropelDaemon.tcp(answer).use { daemon ->
      val connect = connects(daemon.target, token)
      val connection =
          PropelConnection(
              environment(),
              runCommand = { command, onLine ->
                Files.writeString(
                    token,
                    "new",
                ) // As `connect` copies the token that the VM has now.
                connect(command, onLine)
              },
          )
      connection.open().close()
      Files.writeString(token, "old") // A VM that was set up again.

      connection.open().close()

      assertEquals(2, commands.size)
    }
  }

  @Test
  fun `asks again of a runtime that is going down`() {
    var goingDown = false
    val answer = { _: FakePropelDaemon.Request ->
      if (goingDown) {
        goingDown = false
        json(DAEMON_GOING_DOWN, status = 503)
      } else json(fixture("health-firecracker.json"))
    }
    FakePropelDaemon.tcp(answer).use { daemon ->
      val connection = PropelConnection(environment(), connects(daemon.target))
      connection.open().close()
      goingDown = true

      connection.open().close()

      assertEquals(2, commands.size)
    }
  }

  @Test
  fun `what connect says for the user is heard, its error at the end is not`() {
    FakePropelDaemon.tcp(health()).use { daemon ->
      val heard = mutableListOf<String>()
      val connect = connects(daemon.target)
      PropelConnection(
              environment(),
              { command, onLine ->
                onLine("  {\"error\": {}}")
                connect(command, onLine)
              },
          )
          .open(heard::add)
          .close()
      assertEquals(listOf("Starting the VM…"), heard)
    }
  }

  @Test
  fun `a runtime elsewhere without its token, and no runtime here, is said to need one`() {
    val e =
        assertThrows(PropelUnreachableException::class.java) {
          PropelConnection(
                  PropelEnvironment(mapOf("PROPEL_HOST" to "http://10.0.0.2:7171")::get, "Linux"),
                  failing(1, ""),
              )
              .open()
        }
    // It may just as well come from --host, so the variable is not to blame.
    assertEquals(
        "The runtime at http://10.0.0.2:7171 wants its token in PROPEL_API_TOKEN",
        e.message,
    )
    assertTrue(commands.isEmpty())
  }

  @Test
  fun `another error is not one that asking again helps against`() {
    FakePropelDaemon.tcp { json(fixture("error-not-found-route.json"), status = 404) }
        .use { daemon ->
          val connection = PropelConnection(environment(), connects(daemon.target))

          val e = assertThrows(PropelApiException::class.java) { connection.open() }

          assertEquals("route \"POST /v1/nope\" not found", e.message)
          assertEquals(1, commands.size)
        }
  }

  // ── What it offers ──────────────────────────────────────────────────

  @Test
  fun `a gVisor runtime is fine, and says it takes no checkpoints`() {
    FakePropelDaemon.tcp(health("health-gvisor.json")).use { daemon ->
      PropelConnection(environment(), connects(daemon.target)).open().use { client ->
        val features = client.features
        assertFalse(features.takesCheckpoints)
        assertTrue(features.resolvesPlugins)
        assertEquals(1, daemon.requests.size, "the health check told it already")
      }
    }
  }

  @Test
  fun `a runtime from before features is too old, by what connect says`() {
    FakePropelDaemon.unix(health("health.json")).use { daemon ->
      val connection =
          PropelConnection(
              environment(),
              connects(daemon.target, output = fixture("connect-linux-before-features.json")),
          )

      val e = assertThrows(PropelTooOldException::class.java) { connection.open() }

      assertEquals(Features.REQUIRED, e.missing)
      assertTrue(daemon.requests.isEmpty())
    }
  }

  @Test
  fun `and by what it answers itself`() {
    FakePropelDaemon.tcp(health("health.json")).use { daemon ->
      val connection = PropelConnection(environment(), connects(daemon.target))

      assertThrows(PropelTooOldException::class.java) { connection.open() }
      assertThrows(PropelTooOldException::class.java) {
        PropelConnection(
                environment("PROPEL_HOST" to "${daemon.target}", "PROPEL_API_TOKEN" to "t"),
                failing(1, ""),
            )
            .open()
      }
    }
  }

  @Test
  fun `another version of the API is refused`() {
    val output = fixture("connect-firecracker.json").replace("\"api\": 1", "\"api\": 2")
    val e =
        assertThrows(PropelProtocolException::class.java) {
          PropelConnection(
                  environment(),
                  connects(PropelTarget.Tcp("127.0.0.1", 1), output = output),
              )
              .open()
        }
    assertEquals("The Propel runtime speaks version 2 of its API, Propel Dev speaks 1", e.message)
  }

  @Test
  fun `an answer that is no JSON, or names nowhere, is refused`() {
    fun open(output: String) =
        PropelConnection(environment(), { _, _ -> Processes.Result(0, output, "") }).open()

    assertThrows(PropelProtocolException::class.java) { open("not json") }
    assertThrows(PropelProtocolException::class.java) { open("") }
    val nowhere = fixture("connect-firecracker.json").replace("http://127.0.0.1:7171", "nowhere")
    assertThrows(PropelProtocolException::class.java) { open(nowhere) }
  }

  // ── Without asking ──────────────────────────────────────────────────

  @Test
  fun `PROPEL_HOST with PROPEL_API_TOKEN runs nothing`() {
    FakePropelDaemon.tcp(health()).use { daemon ->
      val environment = environment("PROPEL_HOST" to "${daemon.target}", "PROPEL_API_TOKEN" to "ci")

      PropelConnection(environment, failing(1, "")).open().close()

      assertTrue(commands.isEmpty())
      assertEquals("Bearer ci", daemon.requests.single().headers["authorization"])
    }
  }

  // ── When it does not work out ───────────────────────────────────────

  @Test
  fun `the runtime's error keeps its code`() {
    val e =
        assertThrows(PropelApiException::class.java) {
          PropelConnection(
                  environment(),
                  failing(3, "Starting…\n" + fixture("connect-error-unreachable.json")),
              )
              .open()
        }

    assertEquals(PropelApiException.DAEMON_UNREACHABLE, e.code)
    assertTrue(e.retryable)
    assertEquals("unix:/tmp/nonexist.sock", e.details?.get("host")?.asString)
  }

  @Test
  fun `a runtime that says nothing useful`() {
    fun message(result: Processes.Result) =
        assertThrows(PropelUnreachableException::class.java) {
              PropelConnection(environment(), { _, _ -> result }).open()
            }
            .message

    assertEquals(
        "The Propel runtime didn't start (it exited with 8)",
        message(Processes.Result(8, "", "error: something\n{\"no\": \"error\"}\n")),
    )
    assertEquals(
        "The Propel runtime didn't start: it did not finish within 600 s",
        message(Processes.Result(-1, "", "it did not finish within 600 s")),
    )
  }

  @Test
  fun `says so when the runtime is not there`() {
    val none = PropelEnvironment(mapOf("PATH" to "$temp")::get, "Linux")
    val e = assertThrows(PropelUnreachableException::class.java) { PropelConnection(none).open() }
    assertEquals(PropelConnection.NOT_INSTALLED, e.message)
    assertFalse(e.isInstalled)

    val broken = environment("PROPEL_ENGINE" to "$temp/none")
    val run =
        assertThrows(PropelUnreachableException::class.java) { PropelConnection(broken).open() }
    assertTrue(run.message!!.startsWith("The Propel runtime can't be run"), run.message)
    assertTrue(run.isInstalled)
  }

  // ── The command ─────────────────────────────────────────────────────

  @Test
  fun `runs a real command, and hears its standard error as it comes`() {
    assumeFalse(System.getProperty("os.name").startsWith("Windows"))
    val heard = mutableListOf<String>()
    val command = listOf("/bin/sh", "-c", "echo out; echo one >&2; echo two >&2; exit 3")

    val result = Processes.run(command, heard::add, 10_000)

    assertEquals(3, result.exitCode)
    assertEquals("out\n", result.output)
    assertEquals("one\ntwo\n", result.errorOutput)
    assertEquals(listOf("one", "two"), heard)
  }

  @Test
  fun `the runtime's program hears of --host, which only its environment tells`() {
    assumeFalse(System.getProperty("os.name").startsWith("Windows"))
    val engine = temp.resolve("propel-engine")
    Files.writeString(engine, "#!/bin/sh\necho \"for ${'$'}PROPEL_HOST\" >&2\nexit 1\n")
    engine.toFile().setExecutable(true)
    val asked = environment("PROPEL_ENGINE" to "$engine")
    asked.set(PropelEnvironment.HOST, "http://box.example:7171")
    val heard = mutableListOf<String>()

    assertThrows(PropelUnreachableException::class.java) {
      PropelConnection(asked).open(heard::add)
    }

    assertEquals(listOf("for http://box.example:7171"), heard)
  }

  @Test
  fun `gives up on a command that hangs`() {
    assumeFalse(System.getProperty("os.name").startsWith("Windows"))

    val result = Processes.run(listOf("/bin/sleep", "30"), {}, 1_000)

    assertEquals("it did not finish within 1 s", result.errorOutput)
    assertTrue(result.exitCode != 0)
  }

  @Test
  fun `a missing command is an IOException`() {
    assertThrows(IOException::class.java) { Processes.run(listOf("$temp/none"), {}, 1_000) }
  }

  private companion object {
    const val ALL = "\"features\":[\"blobs\",\"guest.renew_entropy\",\"instances.metadata\"]"
    const val DAEMON_GOING_DOWN =
        "{\"error\":{\"code\":\"daemon_unreachable\",\"message\":\"the daemon is shutting " +
            "down\",\"retryable\":true}}"
  }
}
