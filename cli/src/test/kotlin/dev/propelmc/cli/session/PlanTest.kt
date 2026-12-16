package dev.propelmc.cli.session

import com.google.gson.Gson
import dev.propelmc.cli.config.ModeSelection
import dev.propelmc.cli.config.PropelToml
import dev.propelmc.cli.config.ReloadMode
import dev.propelmc.cli.config.RequestedMode
import dev.propelmc.cli.config.ServerSource
import dev.propelmc.cli.config.ServerSpec
import dev.propelmc.cli.config.UnsupportedRecipeException
import dev.propelmc.cli.gradle.MetadataResult
import dev.propelmc.cli.gradle.ProjectMetadata
import dev.propelmc.cli.testing.FakeGradleBridge
import dev.propelmc.cli.testing.shopMetadata
import dev.propelmc.cli.ui.RecordingTerminal
import dev.propelmc.cli.ui.TerminalUI
import java.io.File
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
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
    return Planner(ui, requested, recipe, ProjectBuild(project, gradle))
  }

  private fun plan(
      requested: RequestedMode = RequestedMode.AUTO,
      software: String = "paper",
      compiled: ProjectMetadata = shop,
  ) = planner(requested, software).plan(compiled)

  @Test
  fun `a server that loads a plugin late is left without a jar`() {
    val plan = plan()
    assertEquals(ModeSelection(ReloadMode.DYNAMIC, null, instant = true), plan.selection)
    assertTrue(plan.hasCompanion && !plan.isNative && !plan.isSnapshotOwn)
    assertSame(plan, planner(RequestedMode.AUTO).packed(plan))
    assertEquals(emptyList<String>(), gradle.calls.toList())
    assertEquals(plan.recipe, plan.serverRecipe())
  }

  @Test
  fun `natively the jar is made, and the snapshot is this server's alone`() {
    val plan = plan(RequestedMode.NATIVE)
    assertTrue(plan.isNative && plan.hasCompanion && plan.isSnapshotOwn)
    assertEquals(emptyList<String>(), gradle.calls.toList(), "to plan costs nothing")
    gradle.nextMetadata = shop.copy(version = "packed")
    val packed = checkNotNull(planner(RequestedMode.NATIVE).packed(plan))
    assertEquals(listOf("metadata"), gradle.calls.toList())
    assertEquals("packed", packed.metadata.version)
    assertTrue(packed.needsSameServerAs(plan))
  }

  @Test
  fun `where the companion does not run, the snapshot is as good as any`() {
    val plan = plan(software = "folia")
    assertTrue(plan.isNative && !plan.hasCompanion && !plan.isSnapshotOwn)
    assertEquals(plan.recipe, plan.serverRecipe())
  }

  @Test
  fun `a jar that cannot be made leaves no plan`() {
    gradle.nextMetadataResult = MetadataResult.TaskFailed
    assertNull(planner(RequestedMode.NATIVE).packed(plan(RequestedMode.NATIVE)))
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

  // ── Before the build ────────────────────────────────────────────────

  private fun leave(metadata: ProjectMetadata) =
      File(project, "build/propel/metadata.json").run {
        parentFile.mkdirs()
        writeText(Gson().toJson(metadata))
      }

  @Test
  fun `the last build tells which server the next one is likely to need`() {
    assertNull(planner(RequestedMode.AUTO).foresee(), "there was none")
    leave(shop)
    assertTrue(plan().canStartFromBaseOf(planner(RequestedMode.AUTO).foresee()!!))
    assertEquals(emptyList<String>(), gradle.calls.toList())
  }

  @Test
  fun `nobody foresees a server that takes the plugin's jar, or that there cannot be`() {
    leave(shop)
    assertNull(planner(RequestedMode.NATIVE).foresee())
    assertNull(planner(RequestedMode.AUTO, "velocity").foresee())
  }
}
