package dev.propelmc.cli.ui

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** The console lines are Paper's own, taken from a live server. */
class ServerLogFormatTest {

  @Test
  fun `a console line has its time and level dimmed`() {
    assertEquals(
        "${Ansi.dim("[21:01:10 INFO]:")} [Live] Enabling Live v1.0.0",
        formatServerLine("[21:01:10 INFO]: [Live] Enabling Live v1.0.0"),
    )
  }

  @Test
  fun `any other line is passed on as it is`() {
    val stackTraceLine = "\tat com.example.Main.onEnable(Main.java:7)"
    assertEquals(stackTraceLine, formatServerLine(stackTraceLine))
  }

  @Test
  fun `warnings about the companion's own work are told apart`() {
    assertTrue(
        isAboutTheCompanion(
            "[21:02:02 WARN]: A manual (plugin-induced) save has been detected while server is " +
                "configured to auto-save. This may affect performance."
        )
    )
    assertTrue(
        isAboutTheCompanion(
            "[21:02:07 WARN]: Enabled plugin with unregistered ConfiguredPluginClassLoader " +
                "Live v1.0.0"
        )
    )
    assertFalse(isAboutTheCompanion("[21:02:07 INFO]: [Live] Enabling Live v1.0.0"))
    assertFalse(isAboutTheCompanion("java.lang.IllegalStateException: boom"))
  }
}
