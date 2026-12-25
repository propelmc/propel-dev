package dev.propelmc.cli.commands

import com.google.gson.JsonParser
import dev.propelmc.cli.testing.RenderTestBase
import dev.propelmc.cli.ui.assertEmittedInOrder
import dev.propelmc.cli.ui.assertViewClosed
import java.io.FileNotFoundException
import java.nio.file.AccessDeniedException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** How a command ends when something goes wrong that it knows nothing of. */
class PropelCommandTest : RenderTestBase() {
  private val screen by lazy { newUi() }

  private fun commandThatThrows(problem: Exception) =
      object : PropelCommand("broken", screen.first, environmentOf()) {
        override val answersInJson = true

        override fun act() = throw problem
      }

  private fun errorOf(problem: Exception) =
      commandThatThrows(problem).result("--json").let {
        assertEquals(1, it.statusCode)
        JsonParser.parseString(it.stderr).asJsonObject.getAsJsonObject("error")
      }

  @Test
  fun `a file that cannot be used is named, with what is wrong with it`() {
    val refused = FileNotFoundException("/shop/propel.toml (Permission denied)")
    assertEquals(1, commandThatThrows(refused).exitCode())
    screen.second.assertEmittedInOrder("Cannot go on: /shop/propel.toml (Permission denied)")
    screen.second.assertViewClosed()

    val error = errorOf(AccessDeniedException("/shop/propel.toml"))
    assertEquals("internal", error.get("code").asString)
    assertEquals(
        "Cannot go on: /shop/propel.toml (AccessDeniedException)",
        error.get("message").asString,
    )
  }

  @Test
  fun `a mistake of ours is told with its place, for whoever reports it`() {
    val mistake = IllegalStateException("no such thing")
    assertEquals(1, commandThatThrows(mistake).exitCode())
    screen.second.assertEmittedInOrder(
        "Propel Dev has made a mistake: java.lang.IllegalStateException: no such thing",
        "at dev.propelmc.cli.commands.PropelCommandTest",
        "https://github.com/propelmc/propel-dev/issues",
    )

    val error = errorOf(mistake)
    assertEquals("internal", error.get("code").asString)
    val lines = error.getAsJsonObject("details").getAsJsonArray("lines").map { it.asString }
    assertTrue(lines.first().startsWith("at dev.propelmc.cli."), "$lines")
  }
}
