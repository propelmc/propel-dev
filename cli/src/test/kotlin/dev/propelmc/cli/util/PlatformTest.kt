package dev.propelmc.cli.util

import java.io.File
import java.util.Locale
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class PlatformTest {

  class JavaTwentyTwoConsole(private val terminal: Boolean) {
    @Suppress("unused") // Called by name, as on a real console.
    fun isTerminal(): Boolean = terminal
  }

  @Test
  fun `a console is a terminal unless it says otherwise`() {
    assertTrue(
        Platform.isTerminal("console", String::class.java),
        "Java 21 only has a console when there is a terminal",
    )
    val type = JavaTwentyTwoConsole::class.java
    assertTrue(Platform.isTerminal(JavaTwentyTwoConsole(true), type))
    assertFalse(Platform.isTerminal(JavaTwentyTwoConsole(false), type))
    assertFalse(Platform.isTerminal, "a Gradle test worker has none")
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
      assertEquals("1.5 KB", Platform.formatSize(1536))
      assertEquals("2.0 MB", Platform.formatSize(2L shl 20))
      assertEquals("3.0 GB", Platform.formatSize(3L shl 30))
      assertEquals("1.2s", formatDurationMs(1_234))
    } finally {
      Locale.setDefault(default)
    }
  }
}
