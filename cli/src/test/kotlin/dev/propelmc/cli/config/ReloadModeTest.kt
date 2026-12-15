package dev.propelmc.cli.config

import dev.propelmc.cli.gradle.ProjectMetadata
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ReloadModeTest {

  private val plugin = ProjectMetadata("build/libs/a.jar", "26.3", "a.A", "A", "/p", "1")

  private fun select(
      metadata: ProjectMetadata = plugin,
      software: String = "paper",
      requested: RequestedMode = RequestedMode.AUTO,
  ) =
      ModeSelection.of(
          requested,
          ServerSpec(software, ServerSource.Managed("26.3"), eula = true),
          metadata,
      )

  @Test
  fun `an ordinary plugin is loaded late`() {
    val expected = ModeSelection(ReloadMode.DYNAMIC, reason = null, instant = true)
    assertEquals(expected, select())
    assertEquals(expected, select(software = "purpur"))
  }

  @Test
  fun `a plugin that has to be there at boot falls back to native and says why`() {
    for ((metadata, reason) in
        listOf(
            plugin.copy(bootstrapper = "a.Boot", paperPlugin = true) to "PluginBootstrap",
            plugin.copy(paperPlugin = true) to "paper-plugin.yml",
            plugin.copy(load = "startup") to "load: STARTUP",
        )) {
      val selection = select(metadata)
      assertEquals(ReloadMode.NATIVE, selection.mode)
      assertTrue(selection.reason!!.startsWith(reason), selection.reason)
      assertTrue(selection.instant, "method bodies can still be patched")
    }
  }

  @Test
  fun `native on request needs no reason`() {
    assertEquals(
        ModeSelection(ReloadMode.NATIVE, reason = null, instant = true),
        select(plugin.copy(load = "STARTUP"), requested = RequestedMode.NATIVE),
    )
  }

  @Test
  fun `a server the companion cannot run on is native without instant`() {
    for (software in listOf("folia", "fabric")) {
      val selection = select(software = software)
      assertEquals(ReloadMode.NATIVE, selection.mode)
      assertEquals(false, selection.instant)
      assertTrue(selection.reason!!.contains(software))
    }
  }

  @Test
  fun `a server that loads no plugins is refused`() {
    for (software in listOf("velocity", "vanilla")) {
      val error =
          assertThrows(UnsupportedRecipeException::class.java) { select(software = software) }
      assertTrue(error.message!!.contains(software))
    }
  }
}
