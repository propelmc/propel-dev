package dev.propelmc.cli.server

import dev.propelmc.cli.config.LayerPlanner
import dev.propelmc.cli.config.ProjectJars
import dev.propelmc.cli.config.PropelToml
import dev.propelmc.cli.config.RecipeSynthesizer
import dev.propelmc.cli.config.SnapshotTuning
import dev.propelmc.cli.propel.BuildProgress
import dev.propelmc.cli.propel.PropelClient
import java.nio.file.Path

/** There is no server to have ready for a recipe. The message is for the user. */
internal class WarmRefusedException(message: String, val isAboutEula: Boolean = false) :
    Exception(message)

/**
 * Has Propel make layer 0 ahead of time, for a recipe whose plugin nobody has built yet, or that no
 * project has at all. It is the very one that a session with this recipe will look for.
 */
internal class LayerZeroWarmer(
    projectDir: Path,
    embedded: EmbeddedJars,
    cache: DevCache,
    tuning: SnapshotTuning,
) {
  private val synthesizer = RecipeSynthesizer(ProjectJars(projectDir.toFile()), tuning)
  private val layerZero = LayerZero(projectDir, embedded, cache, SnapshotLookup())

  /**
   * What [warm] is to ask for. Asks nobody, so that a recipe which comes to nothing does not wake
   * Propel. Throws a [WarmRefusedException] for one without layers, or whose EULA nobody accepted.
   */
  fun order(recipe: PropelToml, lock: String?): SnapshotOrder {
    LayerPlanner.problemOf(recipe)?.let { throw WarmRefusedException(it) }
    if (recipe.server.eula != true) {
      throw WarmRefusedException("the Minecraft EULA is not accepted", isAboutEula = true)
    }
    return layerZero.order(synthesizer.layerZero(recipe), lock)
  }

  fun warm(
      client: PropelClient,
      order: SnapshotOrder,
      onProgress: (BuildProgress) -> Unit = {},
  ): WarmResult = layerZero.warm(client, order, onProgress)
}
