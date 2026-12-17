package dev.propelmc.cli.commands

/** What the environment asks of every command that has servers made. */
internal object Switches {
  private const val LAYERED = "PROPEL_DEV_LAYERED"
  private const val REFRESH_BASE = "PROPEL_DEV_REFRESH_BASE"

  /** Why no server is made in layers, or null when they may be. */
  const val NOT_LAYERED = "$LAYERED=0 has every server built as a whole"

  fun wantsLayers(environment: Map<String, String>) = environment[LAYERED] != "0"

  /** Whether to have Propel look for a newer build of Paper, whatever is there. */
  fun wantsNewBase(environment: Map<String, String>) = environment[REFRESH_BASE] == "1"
}
