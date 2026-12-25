package dev.propelmc.cli.commands

import dev.propelmc.cli.propel.PropelEnvironment

/** What the environment asks of every command that has servers made. */
internal object Switches {
  private const val LAYERED = "PROPEL_DEV_LAYERED"

  /** Why no server is made in layers, or null when they may be. */
  const val NOT_LAYERED = "$LAYERED=0 has every server built as a whole"

  fun wantsLayers(environment: PropelEnvironment) = environment.variable(LAYERED) != "0"
}
