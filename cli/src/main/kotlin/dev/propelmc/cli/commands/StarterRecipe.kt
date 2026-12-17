package dev.propelmc.cli.commands

import dev.propelmc.cli.Versions
import dev.propelmc.cli.config.PropelToml
import dev.propelmc.cli.config.PropelTomlWriter
import dev.propelmc.cli.config.ServerSource
import dev.propelmc.cli.config.ServerSpec
import dev.propelmc.cli.gradle.PaperVersionDetector
import dev.propelmc.cli.gradle.ProjectMetadata
import java.io.File

/** The `propel.toml` that `dev new` and `dev init` write. */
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

  /**
   * The Minecraft version of a project without a `propel.toml`: the one that its build names, or
   * else the api-version that its [last build][metadata] wrote. That comes second, as it is 1.21
   * for 1.21.11. Null when neither says, which is when [Versions.PAPER_DEFAULT] has to do.
   */
  fun versionOf(projectDir: File, metadata: ProjectMetadata?): String? =
      PaperVersionDetector.detect(projectDir)
          ?: metadata?.paperApiVersion?.takeIf { it.firstOrNull()?.isDigit() == true }

  fun text(paperVersion: String, eula: Boolean): String =
      PropelTomlWriter.write(recipe(paperVersion, eula), HEADER)
}
