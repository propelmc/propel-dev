package dev.propelmc.cli.config

import com.google.gson.JsonParser
import dev.propelmc.cli.propel.CreateSnapshotRequest
import dev.propelmc.cli.propel.PropelApiException
import dev.propelmc.cli.propel.PropelConnection
import dev.propelmc.cli.testing.FakePropelDaemon
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test

/**
 * Whether `propel dev` takes every key that Propel's recipe has: one that it does not know keeps
 * the project from starting. Propel names the keys of a table as it refuses an unknown one there.
 */
internal class RecipeKeysTest {

  /** For a new Propel, record its answers again: they are those of `propel build`. */
  @Test
  fun `every key that Propel had when its answers were recorded is known`() {
    val recorded = JsonParser.parseString(FakePropelDaemon.fixture("recipe-unknown-keys.json"))
    val answers = recorded.asJsonObject.asMap().mapValues { it.value.asString }
    assertAllKnown(answers)
    assertEquals(setOf("heap", "args"), keysIn(answers.getValue("[java]")))
  }

  @Test
  @Tag("live")
  fun `every key of the Propel that runs here is known`() {
    PropelConnection().open(::println).use { propel ->
      val answers = TABLES.associateWith { table ->
        val request = CreateSnapshotRequest(recipeWith(table))
        val refusal =
            assertThrows(PropelApiException::class.java) { propel.createSnapshot(request) }
        refusal.problems.single()
      }
      assertAllKnown(answers)
    }
  }

  /** [answers] has what Propel said to a [KEY] in each of the [TABLES]. */
  private fun assertAllKnown(answers: Map<String, String>) {
    assertEquals(TABLES, answers.keys)
    val missing = answers.mapValues { (table, answer) -> keysIn(answer) - knownIn(table) }
    assertEquals(emptyMap<String, Set<String>>(), missing.filterValues { it.isNotEmpty() })
  }

  /** Such as "unknown field `nonsense`, expected `heap` or `args`". */
  private fun keysIn(answer: String): Set<String> {
    val (refused, expected) = answer.split("expected", limit = 2)
    assertEquals("unknown field `$KEY`, ", refused)
    return Regex("`(\\w+)`").findAll(expected).map { it.groupValues[1] }.toSet()
  }

  private fun knownIn(table: String): Set<String> {
    val refusal =
        assertThrows(PropelTomlException::class.java) { PropelTomlReader.read(recipeWith(table)) }
    val mark = "$KEY (line "
    val problem = refusal.problems.single { mark in it }
    return problem.substringAfter("expected one of ").split(", ").toSet()
  }

  private companion object {
    const val KEY = "nonsense"
    const val SERVER = "[server]\ntype = \"paper@26.3\"\neula = true\n"

    /** All that have keys of Propel's, by how each begins. The first is the file itself. */
    val TABLES =
        setOf(
            "",
            "[server]",
            "[[server.seed_files]]",
            "[vm]",
            "[java]",
            "[network]",
            "[world]",
            "[[files]]",
            "[snapshot]",
            "[[snapshot.warmup]]",
            "[[plugins]]\nsource = \"modrinth\"",
            "[[plugins]]\nsource = \"url\"",
            "[[plugins]]\nsource = \"path\"",
        )

    fun recipeWith(table: String) =
        when (table) {
          "" -> "$KEY = 1\n$SERVER"
          "[server]" -> "$SERVER$KEY = 1\n"
          else -> "$SERVER$table\n$KEY = 1\n"
        }
  }
}
