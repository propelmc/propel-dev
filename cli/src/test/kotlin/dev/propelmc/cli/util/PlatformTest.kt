package dev.propelmc.cli.util

import dev.propelmc.cli.testing.PseudoTerminal
import dev.propelmc.cli.testing.TerminalQuestion
import dev.propelmc.cli.testing.startMain
import java.io.File
import java.util.Locale
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.DisabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir

class PlatformTest {

  @Test
  fun `nobody sits at a Gradle test worker`() {
    assertFalse(Platform.isTerminal)
  }

  @Test
  @DisabledOnOs(OS.WINDOWS, disabledReason = "a test cannot open a terminal there")
  fun `somebody does where the input and stderr are on a terminal, both of them`() {
    PseudoTerminal().use { terminal ->
      val screen = terminal.file
      assertEquals("true", answerWith(input = screen, errors = screen))
      assertEquals("false", answerWith(input = screen, errors = null))
      assertEquals("false", answerWith(input = null, errors = screen))
    }
  }

  private fun answerWith(input: File?, errors: File?): String {
    val process = startMain(TerminalQuestion, input = input, errors = errors)
    return process.inputStream.reader().use { it.readText().trim() }
  }

  @Test
  fun `the size of a file and of a tree`(@TempDir dir: File) {
    File(dir, "a").writeText("123")
    File(dir, "sub").mkdirs()
    File(dir, "sub/b").writeText("45")

    assertEquals(3, Platform.size(File(dir, "a")))
    assertEquals(5, Platform.size(dir))
    assertEquals(0, Platform.size(File(dir, "missing")))
  }

  @Test
  fun `numbers look the same in every locale`() {
    val default = Locale.getDefault()
    Locale.setDefault(Locale.GERMANY)
    try {
      assertEquals("1023 B", Platform.formatSize(1023))
      assertEquals("1.5 KiB", Platform.formatSize(1536))
      assertEquals("2.0 MiB", Platform.formatSize(2L shl 20))
      assertEquals("3.0 GiB", Platform.formatSize(3L shl 30))
      assertEquals("1.2s", formatDurationMs(1_234))
    } finally {
      Locale.setDefault(default)
    }
  }
}
