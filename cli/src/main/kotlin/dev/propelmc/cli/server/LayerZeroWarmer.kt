package dev.propelmc.cli.server

import dev.propelmc.cli.config.LayerPlanner
import dev.propelmc.cli.config.PluginStarts
import dev.propelmc.cli.config.ProjectJars
import dev.propelmc.cli.config.PropelToml
import dev.propelmc.cli.config.RecipeSynthesizer
import dev.propelmc.cli.config.SnapshotTuning
import dev.propelmc.cli.propel.BuildProgress
import dev.propelmc.cli.propel.PropelClient
import java.nio.file.Path

/** No server is to be had ready. The message is for the user. */
internal class WarmRefusedException(message: String, val isAboutEula: Boolean = false) :
    Exception(message)

/**
 * Has Propel make layer 0 ahead of time, for a recipe whose plugin nobody has built yet, or that no
 * project has at all. It is the very one that a session with this recipe will look for.
 */
internal class LayerZeroWarmer(
    private val projectDir: Path,
    embedded: EmbeddedJars,
    private val cache: DevCache,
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

  /**
   * Whether a plugin of [recipe] may download what it needs. Then a session takes another layer 0,
   * which can be told only once the project's plugin is built.
   */
  fun mayDownload(recipe: PropelToml, lock: String?): Boolean {
    val published = RemoteJars(cache).remembered(recipe, lock).orEmpty()
    return PluginStarts(ProjectJars(projectDir.toFile(), published)).mayDownload(recipe)
  }

  fun warm(
      client: PropelClient,
      order: SnapshotOrder,
      onProgress: (BuildProgress) -> Unit = {},
  ): WarmResult = layerZero.warm(client, order, onProgress)
}
