package dev.propelmc.cli.commands

import dev.propelmc.cli.config.RequestedMode
import dev.propelmc.cli.testing.RenderTestBase
import dev.propelmc.cli.ui.RecordingTerminal
import dev.propelmc.cli.ui.assertEmittedInOrder
import dev.propelmc.cli.ui.assertViewClosed
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DevCommandTest : RenderTestBase() {

  private val sessions = mutableListOf<DevOptions>()

  private fun newCommand(): Pair<DevCommand, RecordingTerminal> {
    val (ui, terminal) = newUi()
    return DevCommand(ui, newPrompts(terminal)) { sessions += it } to terminal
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
            ),
    )

    val options = sessions.single()
    assertTrue(options.freshWorld)
    assertFalse(options.instant)
    assertEquals(25570, options.port)
    assertEquals(0, options.debounceMs)
    assertEquals(RequestedMode.NATIVE, options.mode)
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

  @Test
  fun `a project without a recipe starts all the same`() {
    write("build.gradle.kts", "compileOnly(\"io.papermc.paper:paper-api:1.21.4-R0.1-SNAPSHOT\")")
    val (cmd, t) = newCommand()

    assertEquals(0, cmd.exitCode())

    assertNull(sessions.single().recipe)
    t.assertEmittedInOrder("paper@1.21.4", "propel dev init")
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
  fun `until there is a session, the command says so and fails`() {
    writeRecipe()
    val (ui, terminal) = newUi()

    assertEquals(1, DevCommand(ui, newPrompts(terminal)).exitCode())

    assertTrue(terminal.writes.any { it.contains("pending milestone M2") })
    terminal.assertViewClosed()
  }
}
