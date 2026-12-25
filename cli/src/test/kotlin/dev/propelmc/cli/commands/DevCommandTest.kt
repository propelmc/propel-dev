package dev.propelmc.cli.commands

import com.github.ajalt.clikt.core.ProgramResult
import dev.propelmc.cli.config.RequestedMode
import dev.propelmc.cli.propel.PropelUnreachableException
import dev.propelmc.cli.server.EmbeddedJars
import dev.propelmc.cli.session.EulaRecord
import dev.propelmc.cli.session.SessionServices
import dev.propelmc.cli.testing.FakeGradleBridge
import dev.propelmc.cli.testing.RenderTestBase
import dev.propelmc.cli.ui.EXIT_CANCELLED
import dev.propelmc.cli.ui.RecordingTerminal
import dev.propelmc.cli.ui.assertEmittedInOrder
import dev.propelmc.cli.ui.assertViewClosed
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

class DevCommandTest : RenderTestBase() {

  private val sessions = mutableListOf<DevOptions>()

  private fun newCommand(
      keys: String = "",
      isTty: Boolean = true,
      environment: Map<String, String> = emptyMap(),
  ): Pair<DevCommand, RecordingTerminal> {
    val (ui, terminal) = newUi(keys, isTty)
    return DevCommand(ui, newPrompts(terminal), environment) { sessions += it } to terminal
  }

  @BeforeEach
  fun aProject() {
    write("build.gradle.kts", "")
  }

  private fun writeRecipe(eula: Boolean = true) {
    write(
        "propel.toml",
        "[server]\ntype = \"paper@1.21.11\"\neula = $eula\n" +
            "[server.properties]\nlevel-name = \"arena\"\n",
    )
  }

  @Test
  fun `the defaults`() {
    writeRecipe()
    val (cmd, t) = newCommand()

    assertEquals(0, cmd.exitCode())

    val options = sessions.single()
    assertEquals(canonicalTempDir, options.projectDir)
    assertEquals("paper@1.21.11", options.recipe?.server?.type)
    assertEquals(RequestedMode.AUTO, options.mode)
    assertFalse(options.freshWorld)
    assertTrue(options.instant)
    assertNull(options.port)
    assertEquals(300, options.debounceMs)
    assertTrue(options.parallelStart)
    assertTrue(options.layered)
    assertFalse(options.refreshBase)
    assertTrue(options.smartCold)
    t.assertEmittedInOrder("Propel Dev", "paper@1.21.11", "arena")
    t.assertViewClosed()
  }

  @Test
  fun `every flag reaches the session`() {
    writeRecipe()

    assertEquals(
        0,
        newCommand()
            .first
            .exitCode(
                "--fresh-world",
                "--no-instant",
                "--port",
                "25570",
                "--debounce",
                "0",
                "--mode",
                "native",
                "--no-layered",
            ),
    )

    val options = sessions.single()
    assertTrue(options.freshWorld)
    assertFalse(options.instant)
    assertEquals(25570, options.port)
    assertEquals(0, options.debounceMs)
    assertEquals(RequestedMode.NATIVE, options.mode)
    assertFalse(options.layered)
  }

  @Test
  fun `the environment has a say in how a session starts`() {
    writeRecipe()
    val no =
        mapOf(
            "PROPEL_DEV_PARALLEL_START" to "0",
            "PROPEL_DEV_LAYERED" to "0",
            "PROPEL_DEV_SMART_COLD" to "0",
            "PROPEL_DEV_REFRESH_BASE" to "1",
        )
    newCommand(environment = no).first.exitCode()
    val yes = no.mapValues { (_, value) -> if (value == "0") "1" else "0" }
    newCommand(environment = yes).first.exitCode()

    assertEquals(listOf(false, true), sessions.map { it.parallelStart })
    assertEquals(listOf(false, true), sessions.map { it.layered })
    assertEquals(listOf(false, true), sessions.map { it.smartCold })
    assertEquals(listOf(true, false), sessions.map { it.refreshBase })
  }

  @Test
  fun `values out of range are usage errors`() {
    writeRecipe()
    for (args in
        listOf(
            listOf("--port", "0"),
            listOf("--port", "65536"),
            listOf("--debounce", "-1"),
            listOf("--debounce", "60001"),
            listOf("--mode", "hot"),
        )) {
      assertEquals(1, newCommand().first.exitCode(*args.toTypedArray()), "$args")
    }
    assertEquals(emptyList<DevOptions>(), sessions)
  }

  // ── Without a recipe ────────────────────────────────────────────────

  private fun writePaperProject() =
      write("build.gradle.kts", "compileOnly(\"io.papermc.paper:paper-api:1.21.4-R0.1-SNAPSHOT\")")

  @Test
  fun `a project without a recipe asks for the EULA once, and then starts`() {
    writePaperProject()
    val (cmd, t) = newCommand(DOWN + ENTER)

    assertEquals(0, cmd.exitCode())

    assertNull(sessions.single().recipe)
    t.assertEmittedInOrder("paper@1.21.4", "propel dev init")

    assertEquals(0, newCommand().first.exitCode(), "nobody types anything the second time")
    assertEquals(2, sessions.size)
    assertFalse(file("propel.toml").exists())
  }

  @Test
  fun `where there is no project, nobody is asked to accept anything`() {
    file("build.gradle.kts").delete()
    write("paper/src/main/resources/plugin.yml", "name: Shop")
    val (cmd, t) = newCommand(DOWN + ENTER)

    assertEquals(1, cmd.exitCode())

    assertTrue(sessions.isEmpty())
    assertFalse(t.writes.any { "EULA" in it }, "${t.writes}")
    t.assertEmittedInOrder("There is no Gradle project in this directory", "'cd paper'")
    t.assertViewClosed()
  }

  @Test
  fun `nor where the plugins are in the projects below`() {
    write("shop paper/src/main/resources/plugin.yml", "name: Shop")
    val (cmd, t) = newCommand(DOWN + ENTER)

    assertEquals(1, cmd.exitCode())

    assertTrue(sessions.isEmpty())
    assertFalse(t.writes.any { "EULA" in it }, "${t.writes}")
    t.assertEmittedInOrder("There is no plugin in this project", "'cd \"shop paper\"'")
  }

  @Test
  fun `pressing Enter alone accepts nothing`() {
    writePaperProject()
    val (cmd, t) = newCommand(ENTER)

    assertEquals(1, cmd.exitCode())

    assertTrue(sessions.isEmpty())
    assertFalse(EulaRecord.isAccepted(canonicalTempDir))
    t.assertEmittedInOrder("EULA is not accepted", "propel dev init")
    t.assertViewClosed()
  }

  @Test
  fun `leaving the prompt is a cancel`() {
    writePaperProject()

    assertEquals(EXIT_CANCELLED, newCommand(CTRL_C).first.exitCode())

    assertTrue(sessions.isEmpty())
    assertFalse(EulaRecord.isAccepted(canonicalTempDir))
  }

  @Test
  fun `an answer that cannot be written down is said so, and starts nothing`() {
    writePaperProject()
    write(".propel", "a file where the directory goes")
    val (cmd, t) = newCommand(DOWN + ENTER)

    assertEquals(1, cmd.exitCode())

    assertTrue(sessions.isEmpty())
    t.assertEmittedInOrder("Could not remember that the EULA is accepted")
    t.assertViewClosed()
  }

  @Test
  fun `where nobody can answer, nothing is accepted`() {
    writePaperProject()

    assertEquals(1, newCommand(isTty = false).first.exitCode())

    assertTrue(sessions.isEmpty())
    assertFalse(EulaRecord.isAccepted(canonicalTempDir))
  }

  @Test
  fun `a recipe Propel would refuse starts nothing and lists every problem`() {
    write("propel.toml", "[server]\ntype = \"paper@1.21.11\"\nports = 3\nops = 4\n")
    val (cmd, t) = newCommand()

    assertEquals(1, cmd.exitCode())

    assertEquals(emptyList<DevOptions>(), sessions)
    t.assertEmittedInOrder("propel.toml has problems", "server.ports", "server.ops")
    t.assertViewClosed()
  }

  @Test
  fun `an EULA that is not accepted starts nothing`() {
    writeRecipe(eula = false)
    val (cmd, t) = newCommand()

    assertEquals(1, cmd.exitCode())

    assertEquals(emptyList<DevOptions>(), sessions)
    t.assertEmittedInOrder("EULA is not accepted", "eula = true")
  }

  @Test
  fun `a session that cannot begin says why and what to do`() {
    val (ui, terminal) = newUi()
    val options =
        DevOptions(canonicalTempDir, null, RequestedMode.AUTO, false, true, null, debounceMs = 0)
    val services =
        SessionServices(
            FakeGradleBridge(canonicalTempDir, ui),
            { throw PropelUnreachableException("Propel is not set up") },
            EmbeddedJars(ByteArray(0), ByteArray(0)),
        )

    val failure =
        assertThrows(ProgramResult::class.java) {
          runSession(options, ui, newPrompts(terminal), services)
        }

    assertEquals(1, failure.statusCode)
    terminal.assertEmittedInOrder("Propel is not set up", "propel doctor")
  }
}
