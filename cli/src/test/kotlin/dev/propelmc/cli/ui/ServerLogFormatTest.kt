package dev.propelmc.cli.ui

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class ServerLogFormatTest {

  @Test
  fun `a log line loses its time and keeps its thread and message`() {
    assertEquals(
        "${Ansi.dim("[Server thread/INFO]")} Hello world",
        formatServerLine("[12:34:56] [Server thread/INFO] Hello world"),
    )
    assertEquals(
        "${Ansi.dim("[Async/WARN]")} [MyPlugin] careful",
        formatServerLine("[23:59:59] [Async/WARN] [MyPlugin] careful"),
    )
  }

  @Test
  fun `any other line is passed on as it is`() {
    val stackTraceLine = "\tat com.example.Main.onEnable(Main.java:7)"
    assertEquals(stackTraceLine, formatServerLine(stackTraceLine))
  }
}
