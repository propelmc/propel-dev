package dev.propelmc.companion

import org.bukkit.WorldCreator
import org.bukkit.WorldType

/**
 * A new world generated as `server.properties` would have the default world. Those only ever apply
 * to the default world, and the dev world is another one.
 */
internal object WorldGeneration {

  /** Throws an [IllegalArgumentException], meant for the user, for what this can't generate. */
  fun creator(name: String, properties: Map<String, String>): WorldCreator {
    val creator = WorldCreator(name)
    properties["level-seed"]?.trim()?.takeIf { it.isNotEmpty() }?.let { creator.seed(seed(it)) }
    properties["level-type"]?.let { creator.type(type(it)) }
    properties["generator-settings"]?.let { creator.generatorSettings(it) }
    properties["generate-structures"]?.let { creator.generateStructures(it.toBoolean()) }
    return creator
  }

  /** As Minecraft reads a seed: a number, or any other text by its hash. */
  private fun seed(text: String): Long = text.toLongOrNull() ?: text.hashCode().toLong()

  /** The names before and after Minecraft 1.19. */
  private fun type(text: String): WorldType =
      when (text.lowercase().removePrefix("minecraft:")) {
        "normal",
        "default" -> WorldType.NORMAL
        "flat" -> WorldType.FLAT
        "large_biomes",
        "largebiomes" -> WorldType.LARGE_BIOMES
        "amplified" -> WorldType.AMPLIFIED
        else ->
            throw IllegalArgumentException(
                "the dev world cannot be generated with level-type \"$text\": use normal, flat, " +
                    "large_biomes or amplified, or start from a world with [world] path"
            )
      }
}
