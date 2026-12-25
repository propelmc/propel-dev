package dev.propelmc.cli.ui

import java.io.ByteArrayOutputStream
import java.io.PrintStream
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.parallel.ResourceLock
import org.junit.jupiter.api.parallel.Resources

/** Where the real [AnsiTerminal] writes to. */
@ResourceLock(Resources.SYSTEM_OUT)
@ResourceLock(Resources.SYSTEM_ERR)
class AnsiTerminalTest {
  private val realOut = System.out
  private val realErr = System.err
  private val out = ByteArrayOutputStream()
  private val err = ByteArrayOutputStream()

  @BeforeEach
  fun redirect() {
    System.setOut(PrintStream(out))
    System.setErr(PrintStream(err))
  }

  @AfterEach
  fun restore() {
    System.setOut(realOut)
    System.setErr(realErr)
  }

  @Test
  fun `only what a program reads goes to stdout`() {
    val terminal = AnsiTerminal()
    terminal.write("a spinner")
    terminal.writeLine(" and a line")
    terminal.writeData("""{"checks":[]}""")
    terminal.flush()
    assertEquals("a spinner and a line", err.toString().trimEnd())
    assertEquals("""{"checks":[]}""", out.toString().trimEnd())
  }
}
