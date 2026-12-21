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
    val settings = properties["generator-settings"]?.takeUnless(::isEmpty)
    when {
      settings != null -> creator.generatorSettings(settings)
      creator.type() == WorldType.FLAT -> creator.generatorSettings(DEFAULT_FLAT)
    }
    properties["generate-structures"]?.let { creator.generateStructures(it.toBoolean()) }
    return creator
  }

  /**
   * Minecraft's own flat world, which it falls back to when a flat world's settings are empty (as
   * `server.properties` has them by default), but only after it logs `No key layers in MapLike[{}]`
   * as an ERROR. Spelled out, the same world comes without it.
   */
  internal const val DEFAULT_FLAT =
      """{"layers":[{"block":"minecraft:bedrock","height":1},""" +
          """{"block":"minecraft:dirt","height":2},{"block":"minecraft:grass_block","height":1}],""" +
          """"biome":"minecraft:plains",""" +
          """"structure_overrides":["minecraft:strongholds","minecraft:villages"],""" +
          """"lakes":false,"features":false}"""

  /** Blank, or `{}` with any spacing: no settings at all. */
  private fun isEmpty(settings: String) = settings.filterNot(Char::isWhitespace) in setOf("", "{}")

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
