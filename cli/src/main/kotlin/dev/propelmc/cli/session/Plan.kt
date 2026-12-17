package dev.propelmc.cli.session

import dev.propelmc.cli.config.ModeSelection
import dev.propelmc.cli.config.PropelToml
import dev.propelmc.cli.config.RecipeSynthesizer
import dev.propelmc.cli.config.ReloadMode
import dev.propelmc.cli.config.RequestedMode
import dev.propelmc.cli.config.UnsupportedRecipeException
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

  /**
   * Whether the project's warmup commands run before the plugins are there that it builds on, and
   * so before any of those could serve them.
   */
  val hasIdleWarmup =
      !isNative && metadata.buildsOn.isNotEmpty() && recipe.snapshot.warmup.isNotEmpty()

  /** The recipe to make the server from. */
  fun serverRecipe(): PropelToml = if (hasCompanion) state.builtInto(recipe) else recipe

  /** Whether the server of [other] has everything that this build needs, but for its own files. */
  fun needsSameServerAs(other: Plan): Boolean =
      selection == other.selection &&
          recipe == other.recipe &&
          metadata.inSnapshot() == other.metadata.inSnapshot()

  /**
   * Whether the base snapshot for [other] does for this build too. Never natively, where the plugin
   * is in it. Otherwise one that was built as a whole has the plugin's name and dependencies, and
   * the packages to record. In layers it may be the same nevertheless, which it takes a look to
   * tell.
   */
  fun canStartFromBaseOf(other: Plan): Boolean = !isNative && needsSameServerAs(other)

  private fun ProjectMetadata.inSnapshot() =
      listOf(pluginName, jarPath, depend, softdepend, recordedPackages)
}

/** Works out the [Plan] for the project as it is. */
internal class Planner(
    private val ui: TerminalUI,
    private val requested: RequestedMode,
    private val recipe: ProjectRecipe,
    private val build: ProjectBuild,
) {
  /** Plans for what was just [compiled]. Costs nothing, so every round can ask. */
  fun plan(compiled: ProjectMetadata): Plan {
    recipe.plugin = compiled
    return planFor(compiled)
  }

  /**
   * What [plan] is likely to come to, by what the last build left behind, for whoever cannot wait
   * for this one. Null without a last build, and natively, where the server takes the new jar.
   */
  fun foresee(): Plan? =
      try {
        build.last()?.let(::planFor)?.takeUnless { it.isNative }
      } catch (_: UnsupportedRecipeException) {
        null // The round that follows says so.
      }

  private fun planFor(compiled: ProjectMetadata): Plan {
    val wanted = recipe.effective(compiled)
    val selection = ModeSelection.of(requested, wanted.server, compiled)
    val world = RecipeSynthesizer.devWorld(wanted)
    val state = DevState(build.projectDir.toPath(), selection.mode, world, compiled.pluginName)
    return Plan(compiled, selection, wanted, state)
  }

  /**
   * [plan] with the jar that its server takes, if it takes one. Null when that could not be made,
   * which Gradle's own output has explained by then.
   */
  fun packed(plan: Plan): Plan? {
    if (!plan.isNative) return plan
    val jar = ui.spin("Packaging the plugin...") { build.pack() }.metadataOrNull ?: return null
    return Plan(jar, plan.selection, plan.recipe, plan.state)
  }
}
