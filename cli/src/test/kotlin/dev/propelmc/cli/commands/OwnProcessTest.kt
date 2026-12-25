package dev.propelmc.cli.commands

import dev.propelmc.cli.testing.PseudoTerminal
import dev.propelmc.cli.testing.SessionOfItsOwn
import dev.propelmc.cli.testing.startMain
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.DisabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import sun.misc.Signal
import sun.misc.SignalHandler

/**
 * A session on a terminal of its own, in a program that really ends: whose exit code it is, and
 * what the user still gets to see. [CtrlCTest] has the cases.
 */
@DisabledOnOs(OS.WINDOWS, disabledReason = "it has no signals to send")
internal class OwnProcessTest {
  @TempDir lateinit var project: Path
  @TempDir lateinit var cache: Path

  private fun endedBy(signal: String): Pair<Int, String> =
      PseudoTerminal().use { terminal ->
        val streams = terminal.file
        val process =
            startMain(
                SessionOfItsOwn,
                "$project",
                "$cache",
                "${SessionOfItsOwn.Thing.LOSE_ITS_WORLD}",
                input = streams,
                errors = streams,
            )
        try {
          terminal.awaiting("Watching for changes")
          ProcessBuilder("kill", "-$signal", "${process.pid()}").start().waitFor()
          assertTrue(process.waitFor(PATIENCE_S, TimeUnit.SECONDS), terminal.text)
          process.exitValue() to terminal.text
        } finally {
          process.destroyForcibly()
        }
      }

  @Test
  fun `Ctrl-C ends it with 130 when its world is lost, whichever thread is first`() {
    // The program would inherit that.
    val before = Signal.handle(Signal("INT"), SignalHandler.SIG_DFL)
    Signal.handle(Signal("INT"), before)
    assumeFalse(before == SignalHandler.SIG_IGN, "whoever started this ignores it")

    val (exitCode, text) = endedBy("INT")

    assertEquals(130, exitCode, text)
    assertTrue("The server did not save its world" in text, text)
  }

  @Test
  fun `a kill ends it with 143, once it has said what is lost`() {
    val (exitCode, text) = endedBy("TERM")

    assertEquals(143, exitCode, text)
    val said = text.substringAfterLast("Watching for changes")
    for (words in listOf("The server did not save its world", "Server stopped")) {
      assertTrue(words in said, text)
    }
  }

  private companion object {
    const val PATIENCE_S = 30L
  }
}
