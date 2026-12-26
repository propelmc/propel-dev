package dev.propelmc.cli.testing

import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.condition.DisabledOnOs
import org.junit.jupiter.api.condition.OS

@Timeout(60)
@DisabledOnOs(OS.WINDOWS, disabledReason = "a test cannot open a terminal there")
internal class PseudoTerminalTest {

  @Test
  fun `nobody reads from it any more once it is closed`() {
    val terminal = PseudoTerminal()
    terminal.file.writeText("a word\n")
    terminal.awaiting("a word")
    assertTrue(terminal.isRead)

    terminal.close()

    assertFalse(terminal.isRead)
  }

  @Test
  fun `a program that is still on it is not waited for without end`() {
    val terminal = PseudoTerminal(patienceMs = 100)
    val program = ProcessBuilder("sleep", "300").redirectInput(terminal.file).start()
    try {
      val failure = assertThrows(IllegalStateException::class.java) { terminal.close() }
      assertTrue("still on the terminal" in "${failure.message}", "$failure")
    } finally {
      program.destroyForcibly()
    }
    assertTrue(program.waitFor(30, TimeUnit.SECONDS))
    terminal.close()
    assertFalse(terminal.isRead)
  }
}
