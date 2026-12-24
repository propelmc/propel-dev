package dev.propelmc.companion.testing.legacy

import dev.propelmc.companion.testing.WorldsServerMock

/**
 * What CraftBukkit has in the same place next to its server, and sets up as the class is first
 * used. Which it is only once, so all that a test can tell is that somebody did.
 */
@Suppress("unused") // By name.
internal object CraftLegacy {
  init {
    WorldsServerMock.hasLegacyMaterials = true
  }
}
