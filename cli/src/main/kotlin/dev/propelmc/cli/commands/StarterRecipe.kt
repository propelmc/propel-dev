package dev.propelmc.cli.commands

import dev.propelmc.cli.config.PropelToml
import dev.propelmc.cli.config.PropelTomlWriter
import dev.propelmc.cli.config.ServerSource
import dev.propelmc.cli.config.ServerSpec

/** The `propel.toml` that `create` and `dev init` write. */
internal object StarterRecipe {
  private const val VIEW_DISTANCE = 6L
  private const val SIMULATION_DISTANCE = 4L

  private val HEADER =
      """
      The server this plugin is developed and tested on. Commit it together with propel.lock:
      everybody then gets the same Paper build, plugins and settings.

      Add plugins with plugins = ["modrinth:luckperms@5.5.71", "libs/Other.jar"].
      Leave this project's own plugin out: 'propel dev' loads it.
      """
          .trimIndent()

  /** A flat world and short view distances: quick to generate, and all most plugins need. */
  fun recipe(paperVersion: String, eula: Boolean): PropelToml =
      PropelToml(
          server =
              ServerSpec(
                  software = ServerSpec.PAPER,
                  source = ServerSource.Managed(paperVersion),
                  eula = eula,
                  properties =
                      mapOf(
                          "motd" to "Propel Dev",
                          "level-type" to "minecraft:flat",
                          "view-distance" to VIEW_DISTANCE,
                          "simulation-distance" to SIMULATION_DISTANCE,
                          "spawn-protection" to 0L,
                      ),
              )
      )

  fun text(paperVersion: String, eula: Boolean): String =
      PropelTomlWriter.write(recipe(paperVersion, eula), HEADER)
}
