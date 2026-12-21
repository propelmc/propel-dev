package dev.propelmc.companion

import org.bukkit.WorldType
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.mockbukkit.mockbukkit.MockBukkit

class WorldGenerationTest {

  @BeforeEach
  fun setUp() {
    MockBukkit.mock()
  }

  @AfterEach
  fun tearDown() {
    MockBukkit.unmock()
  }

  @Test
  fun `takes over everything that decides how a world looks`() {
    val creator =
        WorldGeneration.creator(
            "dev",
            mapOf(
                "level-seed" to "42",
                "level-type" to "minecraft:flat",
                "generator-settings" to """{"layers":[]}""",
                "generate-structures" to "false",
            ),
        )

    assertEquals("dev", creator.name())
    assertEquals(42, creator.seed())
    assertEquals(WorldType.FLAT, creator.type())
    assertEquals("""{"layers":[]}""", creator.generatorSettings())
    assertFalse(creator.generateStructures())
  }

  @Test
  fun `says nothing about what the recipe leaves open`() {
    val creator = WorldGeneration.creator("dev", emptyMap())

    assertEquals(WorldType.NORMAL, creator.type())
    assertTrue(creator.generateStructures())
  }

  @ParameterizedTest
  @CsvSource(value = ["NULL", "''", "{}", "' { } '"], nullValues = ["NULL"])
  fun `spells out Minecraft's own flat world where the settings are empty`(settings: String?) {
    val properties =
        mapOf("level-type" to "minecraft:flat") +
            listOfNotNull(settings?.let { "generator-settings" to it })

    assertEquals(
        WorldGeneration.DEFAULT_FLAT,
        WorldGeneration.creator("dev", properties).generatorSettings(),
    )
  }

  @Test
  fun `gives no settings to a world that is not flat`() {
    val creator =
        WorldGeneration.creator(
            "dev",
            mapOf("level-type" to "minecraft:normal", "generator-settings" to "{}"),
        )

    assertEquals("", creator.generatorSettings())
  }

  @Test
  fun `reads a seed as Minecraft does`() {
    fun seed(text: String) = WorldGeneration.creator("dev", mapOf("level-seed" to text)).seed()

    assertEquals(-7, seed(" -7 "))
    assertEquals("glacier".hashCode().toLong(), seed("glacier"))
    // Empty is the default, and means a random one.
    assertTrue(setOf(seed(""), seed(""), seed("")).size > 1)
  }

  @ParameterizedTest
  @CsvSource(
      "normal, NORMAL",
      "minecraft:normal, NORMAL",
      "default, NORMAL",
      "FLAT, FLAT",
      "minecraft:large_biomes, LARGE_BIOMES",
      "largebiomes, LARGE_BIOMES",
      "amplified, AMPLIFIED",
  )
  fun `knows every type Minecraft has`(text: String, type: WorldType) {
    assertEquals(type, WorldGeneration.creator("dev", mapOf("level-type" to text)).type())
  }

  @Test
  fun `names a type that only a datapack could have`() {
    val e =
        assertThrows(IllegalArgumentException::class.java) {
          WorldGeneration.creator("dev", mapOf("level-type" to "terralith:overworld"))
        }

    assertTrue(e.message!!.contains("level-type \"terralith:overworld\""), e.message)
  }
}
