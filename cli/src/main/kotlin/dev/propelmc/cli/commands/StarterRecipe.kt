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
      The server this plugin is developed and tested on. Commit it: everybody then gets the
      same build of Paper, plugins and settings. 'propel dev warm --refresh' moves it to
      Paper's newest build.

      Add plugins with plugins = ["modrinth:luckperms@5.5.71", "libs/Other.jar"].
      Leave this project's own plugin out: 'propel dev' loads it.
      """
          .trimIndent()

  /** A flat world and short view distances: quick to generate, and all most plugins need. */
  fun recipe(paper: ServerSource.Managed, eula: Boolean): PropelToml =
      PropelToml(
          server =
              ServerSpec(
                  software = ServerSpec.PAPER,
                  source = paper,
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
   * else the one that its [last build][metadata] found. Null when neither says, which is when
   * [Versions.PAPER_DEFAULT] has to do.
   */
  fun versionOf(projectDir: File, metadata: ProjectMetadata?): String? =
      PaperVersionDetector.detect(projectDir) ?: metadata?.paperVersion?.ifEmpty { null }

  fun text(paper: ServerSource.Managed, eula: Boolean): String =
      PropelTomlWriter.write(recipe(paper, eula), HEADER)
}
