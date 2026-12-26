package dev.propelmc.cli.commands

import dev.propelmc.cli.config.RequestedMode
import dev.propelmc.cli.propel.PropelUnreachableException
import dev.propelmc.cli.server.DevCache
import dev.propelmc.cli.server.EmbeddedJars
import dev.propelmc.cli.session.EulaRecord
import dev.propelmc.cli.session.SessionLock
import dev.propelmc.cli.session.SessionServices
import dev.propelmc.cli.testing.FakeGradleBridge
import dev.propelmc.cli.testing.RenderTestBase
import dev.propelmc.cli.testing.testServices
import dev.propelmc.cli.testing.testWarmUp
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
    val command =
        DevCommand(ui, newPrompts(terminal), environmentOf(environment)) { sessions += it }
    return command to terminal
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
                "--no-layers",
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
  fun `propel_toml has the mode, and the option wins over it`() {
    writeRecipe()
    file("propel.toml").appendText("[dev]\nmode = \"native\"\n")
    newCommand().first.exitCode()
    newCommand().first.exitCode("--mode", "auto")
    assertEquals(listOf(RequestedMode.NATIVE, RequestedMode.AUTO), sessions.map { it.mode })
  }

  @Test
  fun `the environment has a say in how a session starts`() {
    writeRecipe()
    val no =
        mapOf(
            "PROPEL_DEV_PARALLEL_START" to "0",
            "PROPEL_DEV_LAYERED" to "0",
            "PROPEL_DEV_SMART_COLD" to "0",
        )
    newCommand(environment = no).first.exitCode()
    val yes = no.mapValues { (_, value) -> if (value == "0") "1" else "0" }
    newCommand(environment = yes).first.exitCode()

    assertEquals(listOf(false, true), sessions.map { it.parallelStart })
    assertEquals(listOf(false, true), sessions.map { it.layered })
    assertEquals(listOf(false, true), sessions.map { it.smartCold })
  }

  @Test
  fun `values out of range are usage errors`() {
    writeRecipe()
    for (args in
        listOf(
            listOf("--port", "0"),
            listOf("--port", "65536"),
            listOf("--debounce", "-1"),
            listOf("--debounce", "61"),
            listOf("--debounce", "2m"),
            listOf("--mode", "hot"),
        )) {
      val (cmd, t) = newCommand()
      assertEquals(14, cmd.exitCode(*args.toTypedArray()), "$args")
      t.assertEmittedInOrder("Invalid value for ${args.first()}", "Run 'propel dev --help'")
    }
    assertEquals(emptyList<DevOptions>(), sessions)
  }

  @Test
  fun `the quiet time is in seconds where no unit is given, as every duration`() {
    writeRecipe()
    for (time in listOf("2", "150ms", "1m")) newCommand().first.exitCode("--debounce", time)
    assertEquals(listOf(2_000L, 150L, 60_000L), sessions.map { it.debounceMs })
  }

  @Test
  fun `--eula accepts it for this session, and leaves propel_toml as it is`() {
    writeRecipe(eula = false)
    val before = file("propel.toml").readText()

    assertEquals(0, newCommand(isTty = false).first.exitCode("--eula"))

    assertEquals(true, sessions.single().recipe?.server?.eula)
    assertTrue(sessions.single().eula)
    assertEquals(before, file("propel.toml").readText())
    assertEquals(14, newCommand().first.exitCode(), "the next one is asked again")
  }

  @Test
  fun `--eula answers the question where there is no recipe`() {
    writePaperProject()
    assertEquals(0, newCommand(isTty = false).first.exitCode("--eula"))
    assertTrue(EulaRecord.isAccepted(canonicalTempDir))
    assertEquals(1, sessions.size)
  }

  @Test
  fun `--refresh has propel_toml name the newest build before the session starts`() {
    writeRecipe()
    val (ui, terminal) = newUi()
    val warmUp = testWarmUp(ui, home.toPath().resolve("cache"))
    val services = testServices(warmUp) { 200 }
    val cmd =
        DevCommand(ui, newPrompts(terminal), environmentOf(), services = services) {
          sessions += it
        }

    assertEquals(0, cmd.exitCode("--refresh"))

    assertEquals("paper@1.21.11#200", sessions.single().recipe?.server?.type)
    assertTrue("paper@1.21.11#200" in file("propel.toml").readText())
    assertTrue(sessions.single().refreshBase)
  }

  @Test
  fun `but not under another session, which would take it`() {
    writeRecipe()
    val before = file("propel.toml").readText()
    val (cmd, t) = newCommand()

    SessionLock.take(canonicalTempDir).use { assertEquals(13, cmd.exitCode("--refresh")) }

    t.assertEmittedInOrder("Another 'propel dev' is running in this project", "'propel dev stop'")
    assertEquals(before, file("propel.toml").readText())
    assertTrue(sessions.isEmpty())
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

    assertEquals(14, cmd.exitCode())

    assertTrue(sessions.isEmpty())
    assertFalse(t.writes.any { "EULA" in it }, "${t.writes}")
    t.assertEmittedInOrder("There is no Gradle project in this directory", "'cd paper'")
    t.assertViewClosed()
  }

  @Test
  fun `nor where the plugins are in the projects below`() {
    write("shop paper/src/main/resources/plugin.yml", "name: Shop")
    val (cmd, t) = newCommand(DOWN + ENTER)

    assertEquals(14, cmd.exitCode())

    assertTrue(sessions.isEmpty())
    assertFalse(t.writes.any { "EULA" in it }, "${t.writes}")
    t.assertEmittedInOrder("There is no plugin in this project", "'cd \"shop paper\"'")
  }

  @Test
  fun `pressing Enter alone accepts nothing`() {
    writePaperProject()
    val (cmd, t) = newCommand(ENTER)

    assertEquals(ExitCodes.CANCELLED, cmd.exitCode())

    assertTrue(sessions.isEmpty())
    assertFalse(EulaRecord.isAccepted(canonicalTempDir))
    t.assertEmittedInOrder("No server starts without the Minecraft EULA", "--eula")
    t.assertViewClosed()
  }

  @Test
  fun `leaving the prompt is a cancel`() {
    writePaperProject()

    assertEquals(ExitCodes.CANCELLED, newCommand(CTRL_C).first.exitCode())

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

    val (cmd, t) = newCommand(isTty = false)
    assertEquals(14, cmd.exitCode())
    t.assertEmittedInOrder("The Minecraft EULA isn't accepted", "--eula")

    assertTrue(sessions.isEmpty())
    assertFalse(EulaRecord.isAccepted(canonicalTempDir))
  }

  @Test
  fun `a recipe Propel would refuse starts nothing and lists every problem`() {
    write("propel.toml", "[server]\ntype = \"paper@1.21.11\"\nports = 3\nops = 4\n")
    val (cmd, t) = newCommand()

    assertEquals(14, cmd.exitCode())

    assertEquals(emptyList<DevOptions>(), sessions)
    t.assertEmittedInOrder("propel.toml has problems", "server.ports", "server.ops")
    t.assertViewClosed()
  }

  @Test
  fun `however many they are`() {
    val keys = (1..20).map { "wrong$it" }
    write(
        "propel.toml",
        "[server]\ntype = \"paper@26.3\"\n" + keys.joinToString("") { "$it = 1\n" },
    )
    val (cmd, t) = newCommand()

    assertEquals(14, cmd.exitCode())

    for (key in keys) assertTrue(t.writes.any { "$key (" in it }, "$key in ${t.writes}")
  }

  @Test
  fun `an EULA that is not accepted starts nothing`() {
    writeRecipe(eula = false)
    val (cmd, t) = newCommand()

    assertEquals(14, cmd.exitCode())

    assertEquals(emptyList<DevOptions>(), sessions)
    t.assertEmittedInOrder("EULA isn't accepted", "--eula", "eula = true")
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
            cache = DevCache(home.toPath().resolve("cache")),
        )

    val failure =
        assertThrows(CommandFailed::class.java) {
          runSession(options, ui, newPrompts(terminal), services)
        }

    assertEquals("daemon_unreachable", failure.code)
    assertEquals("Propel is not set up", failure.message)
    assertTrue("propel doctor" in failure.hints.single(), "${failure.hints}")
  }
}
