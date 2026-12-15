package dev.propelmc.cli.propel

import dev.propelmc.cli.testing.FakePropelDaemon
import dev.propelmc.cli.testing.FakePropelDaemon.Companion.fixture
import dev.propelmc.cli.testing.FakePropelDaemon.Companion.json
import dev.propelmc.cli.testing.FakePropelDaemon.Companion.recorded
import java.io.IOException
import java.net.ServerSocket
import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class PropelConnectionTest {

  @TempDir lateinit var temp: Path

  private val commands = mutableListOf<List<String>>()

  private fun environment(vararg variables: Pair<String, String>) =
      PropelEnvironment(
          (mapOf("PROPEL_HOME" to "$temp") + variables)::get,
          "Linux",
          systemHome = temp.resolve("system"),
      )

  private fun ok() = PropelConnection.CommandResult(0, "")

  @Test
  fun `a daemon that answers is not woken`() {
    FakePropelDaemon.tcp { json(fixture("health.json")) }
        .use { daemon ->
          val connection =
              PropelConnection(
                  environment("PROPEL_HOST" to "${daemon.target}"),
                  { command, _ -> ok().also { commands += command } },
              )

          connection.open().close()

          assertTrue(commands.isEmpty())
          assertEquals(1, daemon.requests.size)
        }
  }

  @Test
  fun `a sleeping daemon is woken, and its token read again`() {
    val port = ServerSocket(0).use { it.localPort }
    val target = PropelTarget.Tcp("127.0.0.1", port)
    val heard = mutableListOf<String>()
    var started: FakePropelDaemon? = null
    val connection =
        PropelConnection(
            environment("PROPEL_BIN" to "/opt/propel"),
            { command, onLine ->
              commands += command
              onLine("Starting propel-vm…")
              Files.writeString(temp.resolve("api-token"), "fresh")
              started = FakePropelDaemon.tcp { json(fixture("health.json")) }
              ok()
            },
            // The port a daemon will have cannot be chosen, so the first try goes to a dead one.
            { _, token -> PropelClient(started?.target ?: target, token) },
        )
    try {
      connection.open(heard::add).close()

      assertEquals(listOf(listOf("/opt/propel", "snapshots", "ls", "--json")), commands)
      assertEquals(listOf("Starting propel-vm…"), heard)
      assertEquals("Bearer fresh", started?.requests?.single()?.headers?.get("authorization"))
    } finally {
      started?.close()
    }
  }

  @Test
  fun `a refused token is read again too`() {
    Files.writeString(temp.resolve("api-token"), "old")
    val answer = { request: FakePropelDaemon.Request ->
      if (request.headers["authorization"] == "Bearer new") json(fixture("health.json"))
      else recorded("error-unauthorized.http")
    }
    FakePropelDaemon.tcp(answer).use { daemon ->
      val host = "${daemon.target}"
      val connection =
          PropelConnection(
              environment("PROPEL_HOST" to host),
              { command, _ ->
                commands += command
                Files.writeString(temp.resolve("api-token"), "new")
                ok()
              },
          )

      connection.open().close()

      val expected = listOf("propel", "snapshots", "ls", "--json", "--host", host)
      assertEquals(listOf(expected), commands)
      assertEquals(2, daemon.requests.size)
    }
  }

  @Test
  fun `another error is not one that waking helps against`() {
    FakePropelDaemon.tcp { json(fixture("error-not-found-route.json"), status = 404) }
        .use { daemon ->
          val connection =
              PropelConnection(
                  environment("PROPEL_HOST" to "${daemon.target}"),
                  { command, _ -> ok().also { commands += command } },
              )

          val e = assertThrows(PropelApiException::class.java) { connection.open() }

          assertEquals("route \"POST /v1/nope\" not found", e.message)
          assertTrue(commands.isEmpty())
        }
  }

  @Test
  fun `a daemon that stays away is reported after one try`() {
    val environment = environment("PROPEL_HOST" to "unix:$temp/none.sock")
    val connection =
        PropelConnection(environment, { command, _ -> ok().also { commands += command } })

    val e = assertThrows(PropelUnreachableException::class.java) { connection.open() }

    assertEquals(1, commands.size)
    assertTrue(e.message!!.startsWith("No answer from Propel at unix:"), e.message)
  }

  @Test
  fun `says why Propel could not start its daemon`() {
    val environment = environment("PROPEL_HOST" to "unix:$temp/none.sock")

    fun message(result: PropelConnection.CommandResult) =
        assertThrows(PropelUnreachableException::class.java) {
              PropelConnection(environment, { _, _ -> result }).open()
            }
            .message

    assertEquals(
        "Propel could not start its daemon: error: not set up",
        message(PropelConnection.CommandResult(8, "error: not set up\n")),
    )
    assertEquals(
        "Propel could not start its daemon: it exited with 8",
        message(PropelConnection.CommandResult(8, "")),
    )
  }

  @Test
  fun `says so when Propel is not installed`() {
    val environment =
        environment("PROPEL_HOST" to "unix:$temp/none.sock", "PROPEL_BIN" to "$temp/no-propel")

    val e =
        assertThrows(PropelUnreachableException::class.java) {
          PropelConnection(environment).open()
        }

    assertTrue(e.message!!.contains("Propel itself could not be run either"), e.message)
  }

  @Test
  fun `runs a real command and hears its standard error`() {
    assumeFalse(System.getProperty("os.name").startsWith("Windows"))
    val heard = mutableListOf<String>()
    val command = listOf("/bin/sh", "-c", "echo out; echo one >&2; echo two >&2; exit 3")

    val result = PropelConnection.run(command, heard::add, 10_000)

    assertEquals(3, result.exitCode)
    assertEquals("one\ntwo\n", result.errorOutput)
    assertEquals(listOf("one", "two"), heard)
  }

  @Test
  fun `gives a command that hangs up`() {
    assumeFalse(System.getProperty("os.name").startsWith("Windows"))

    val result = PropelConnection.run(listOf("/bin/sleep", "30"), {}, 1_000)

    assertEquals("it did not finish within 1 s", result.errorOutput)
    assertTrue(result.exitCode != 0)
  }

  @Test
  fun `a missing command is an IOException`() {
    assertThrows(IOException::class.java) { PropelConnection.run(listOf("$temp/none"), {}, 1_000) }
  }
}
