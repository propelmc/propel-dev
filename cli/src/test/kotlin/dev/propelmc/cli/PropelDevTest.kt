package dev.propelmc.cli

import com.github.ajalt.clikt.core.parse
import com.github.ajalt.clikt.testing.test
import dev.propelmc.cli.commands.DevCommand
import dev.propelmc.cli.commands.DevOptions
import dev.propelmc.cli.testing.RenderTestBase
import dev.propelmc.cli.testing.testWarmUp
import dev.propelmc.cli.ui.assertEmittedInOrder
import dev.propelmc.cli.ui.assertViewClosed
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** The program from its arguments on: that each way to call it reaches the right command. */
class PropelDevTest : RenderTestBase() {

  // Lazy: the commands take the working directory when they are made.
  private val ui by lazy { newUi() }
  private val terminal by lazy { ui.second }
  private val sessions = mutableListOf<DevOptions>()
  private val program by lazy {
    val prompts = newPrompts(terminal)
    val warmUp = testWarmUp(ui.first, home.toPath().resolve("cache"))
    PropelDev(
        ui.first,
        prompts,
        DevCommand(ui.first, prompts, emptyMap(), warmUp) { sessions += it },
    )
  }

  @Test
  fun `without arguments it lists the commands`() {
    program.parse(emptyList())

    terminal.assertEmittedInOrder(
        "Propel Dev vdev",
        "dev",
        "dev init",
        "dev clean",
        "dev warm",
        "create",
        "propel dev --help",
    )
    terminal.assertViewClosed()
  }

  @Test
  fun `--version prints the version alone`() {
    val result = program.test("--version")
    assertEquals("propel-dev dev\n", result.output)
    assertEquals(0, result.statusCode)
  }

  @Test
  fun `--help lists the subcommands and an unknown one is refused`() {
    val help = program.test("--help")
    assertEquals(0, help.statusCode)
    assertTrue(help.output.contains("dev") && help.output.contains("create"), help.output)

    val unknown = program.test("build")
    assertEquals(1, unknown.statusCode)
    assertTrue(unknown.output.contains("no such subcommand build"), unknown.output)
  }

  @Test
  fun `dev runs the session, with and without flags`() {
    write("propel.toml", "[server]\ntype = \"paper@1.21.11\"\neula = true\n")

    assertEquals(0, program.exitCode("dev"))
    assertEquals(0, program.exitCode("dev", "--fresh-world", "--port", "25570"))
    assertEquals(listOf(null, 25570), sessions.map { it.port })
  }

  @Test
  fun `dev init does not start a session`() {
    assertEquals(1, program.exitCode("dev", "init"))

    assertTrue(terminal.writes.any { it.contains("No build.gradle.kts") })
    assertTrue(sessions.isEmpty())
  }

  @Test
  fun `dev clean does not start a session`() {
    assertEquals(0, program.exitCode("dev", "clean", "--all", "--force"))

    assertTrue(terminal.writes.any { it.contains("Nothing to clean") })
    assertTrue(sessions.isEmpty())
    assertFalse(terminal.writes.any { it.contains("propel dev --help") }, "nor the overview")
  }

  @Test
  fun `dev warm does not start a session`() {
    assertEquals(1, program.exitCode("dev", "warm"))

    assertTrue(terminal.writes.any { it.contains("the Minecraft EULA is not accepted") })
    assertTrue(sessions.isEmpty())
  }

  @Test
  fun `create and new are the same command`() {
    assertEquals(0, program.exitCode("create", "first"))
    assertEquals(0, program.exitCode("new", "second"))

    assertTrue(file("first/propel.toml").isFile)
    assertTrue(file("second/propel.toml").isFile)
  }
}
