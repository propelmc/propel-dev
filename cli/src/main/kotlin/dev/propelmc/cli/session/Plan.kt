package dev.propelmc.cli.session

import dev.propelmc.cli.config.ModeSelection
import dev.propelmc.cli.config.PropelToml
import dev.propelmc.cli.config.RecipeSynthesizer
import dev.propelmc.cli.config.ReloadMode
import dev.propelmc.cli.config.RequestedMode
import dev.propelmc.cli.gradle.ProjectMetadata
import dev.propelmc.cli.ui.TerminalUI

/** One build of the plugin, and the server it needs. */
internal class Plan(
    val metadata: ProjectMetadata,
    val selection: ModeSelection,
    /** The project's own, without anything the session adds. */
    val recipe: PropelToml,
    val state: DevState,
) {
  val isNative = selection.mode == ReloadMode.NATIVE

  /** The companion does what patches, saves and loads. Without it, a server is only started. */
  val hasCompanion = selection.instant

  /** Whether the snapshot is of this state, which the server it starts will have moved on from. */
  val isSnapshotOwn = isNative && hasCompanion

  /** The recipe to make the server from. */
  fun serverRecipe(): PropelToml = if (hasCompanion) state.builtInto(recipe) else recipe

  /**
   * Whether the base snapshot for [other] does for this build too. Never natively, where the plugin
   * is in it. Otherwise it has the plugin's name and dependencies, and the packages to record.
   */
  fun runsOnServerOf(other: Plan?): Boolean =
      other != null &&
          !isNative &&
          selection == other.selection &&
          recipe == other.recipe &&
          metadata.inSnapshot() == other.metadata.inSnapshot()

  private fun ProjectMetadata.inSnapshot() =
      listOf(pluginName, jarPath, depend, softdepend, recordedPackages)
}

/** Works out the [Plan] for the project as it is. */
internal class Planner(
    private val ui: TerminalUI,
    private val requested: RequestedMode,
    val recipe: ProjectRecipe,
    val build: ProjectBuild,
) {
  /**
   * Plans for what was compiled last, and makes the jar if the server takes one. Null when that
   * failed, which Gradle's own output has explained by then.
   */
  fun plan(): Plan? {
    val compiled = build.metadata().metadataOrNull ?: return null
    val wanted = recipe.effective(compiled)
    val selection = ModeSelection.of(requested, wanted.server, compiled)
    val metadata =
        if (selection.mode == ReloadMode.DYNAMIC) compiled
        else ui.spin("Packaging the plugin...") { build.packaged() }.metadataOrNull ?: return null
    recipe.plugin = metadata
    val world = RecipeSynthesizer.devWorld(wanted)
    val state = DevState(build.projectDir.toPath(), selection.mode, world, metadata.pluginName)
    return Plan(metadata, selection, wanted, state)
  }
}
