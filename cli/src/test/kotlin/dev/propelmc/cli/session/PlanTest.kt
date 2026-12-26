package dev.propelmc.cli.session

import dev.propelmc.cli.config.DevSpec
import dev.propelmc.cli.config.ModeSelection
import dev.propelmc.cli.config.PropelToml
import dev.propelmc.cli.config.ReloadMode
import dev.propelmc.cli.config.RequestedMode
import dev.propelmc.cli.config.ServerSource
import dev.propelmc.cli.config.ServerSpec
import dev.propelmc.cli.config.UnsupportedRecipeException
import dev.propelmc.cli.gradle.ProjectMetadata
import dev.propelmc.cli.testing.FakeGradleBridge
import dev.propelmc.cli.testing.leaveBuild
import dev.propelmc.cli.testing.shopMetadata
import dev.propelmc.cli.ui.RecordingTerminal
import dev.propelmc.cli.ui.TerminalUI
import java.io.File
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class PlanTest {

  @TempDir lateinit var project: File
  private val ui = TerminalUI(RecordingTerminal())
  private val shop = shopMetadata()
  private val gradle by lazy { FakeGradleBridge(project, ui, nextMetadata = shop) }

  private fun planner(requested: RequestedMode, software: String = "paper"): Planner {
    val server = ServerSpec(software, ServerSource.Managed("26.3"), eula = true)
    val recipe = ProjectRecipe(project, PropelToml(server))
    return Planner(requested, recipe, ProjectBuild(project, gradle))
  }

  private fun plan(
      requested: RequestedMode = RequestedMode.AUTO,
      software: String = "paper",
      compiled: ProjectMetadata = shop,
  ) = planner(requested, software).plan(compiled)

  @Test
  fun `a server that loads a plugin late has a companion that does so`() {
    val plan = plan()
    assertEquals(ModeSelection(ReloadMode.DYNAMIC, null, instant = true), plan.selection)
    assertTrue(plan.hasCompanion && !plan.isNative && !plan.isSnapshotOwn)
    assertEquals(plan.recipe, plan.serverRecipe())
  }

  @Test
  fun `natively the snapshot is this server's alone`() {
    val plan = plan(RequestedMode.NATIVE)
    assertTrue(plan.isNative && plan.hasCompanion && plan.isSnapshotOwn)
    assertEquals(emptyList<String>(), gradle.calls.toList(), "to plan costs nothing")
  }

  @Test
  fun `where the companion does not run, the snapshot is as good as any`() {
    val plan = plan(software = "folia")
    assertTrue(plan.isNative && !plan.hasCompanion && !plan.isSnapshotOwn)
    assertEquals(plan.recipe, plan.serverRecipe())
  }

  @Test
  fun `a server without plugins is refused`() {
    assertThrows(UnsupportedRecipeException::class.java) { plan(software = "velocity") }
  }

  @Test
  fun `a server does for another build until something that is in its snapshot changes`() {
    val plan = plan()
    assertTrue(plan().canStartFromBaseOf(plan))
    assertTrue(plan(compiled = shop.copy(version = "1.1")).canStartFromBaseOf(plan))

    for (other in listOf(shop.copy(pluginName = "Market"), shop.copy(depend = listOf("Vault")))) {
      assertFalse(plan(compiled = other).canStartFromBaseOf(plan), "$other")
    }
    assertFalse(plan(software = "purpur").canStartFromBaseOf(plan))
    val native = plan(RequestedMode.NATIVE)
    assertTrue(native.needsSameServerAs(native))
    assertFalse(native.canStartFromBaseOf(native), "the plugin is in it")
  }

  @Test
  fun `whose data is to be kept too is in it by the name that Bukkit has for them`() {
    val server = ServerSpec("paper", ServerSource.Managed("26.3"), eula = true)
    val recipe = PropelToml(server, dev = DevSpec(keepData = listOf("Train Carts")))
    val build = ProjectBuild(project, gradle)
    val plan = Planner(RequestedMode.AUTO, ProjectRecipe(project, recipe), build).plan(shop)
    assertEquals(listOf("Train_Carts"), plan.metadata.descriptor.keepData)
    assertFalse(plan.canStartFromBaseOf(plan()))
  }

  // ── Before the build ────────────────────────────────────────────────

  @Test
  fun `the last build tells which server the next one is likely to need`() {
    assertNull(planner(RequestedMode.AUTO).foresee(), "there was none")
    leaveBuild(project, shop)
    assertTrue(plan().canStartFromBaseOf(planner(RequestedMode.AUTO).foresee()!!))
    assertEquals(emptyList<String>(), gradle.calls.toList())
  }

  @Test
  fun `nobody foresees a server that takes the plugin's jar, or that there cannot be`() {
    leaveBuild(project, shop)
    assertNull(planner(RequestedMode.NATIVE).foresee())
    assertNull(planner(RequestedMode.AUTO, "velocity").foresee())
  }
}
