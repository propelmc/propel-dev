package dev.propelmc.companion

import java.util.Random
import java.util.logging.Handler
import java.util.logging.LogRecord
import java.util.logging.Logger
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

/** That real servers draw numbers of their own is in `:cli:liveTest`. */
class RandomNumbersTest {

  private val warnings = mutableListOf<String>()
  private val logger =
      Logger.getAnonymousLogger().apply {
        useParentHandlers = false
        addHandler(
            object : Handler() {
              override fun publish(record: LogRecord) {
                warnings += record.message
              }

              override fun flush() = Unit

              override fun close() = Unit
            }
        )
      }

  @BeforeEach
  fun restore() {
    Entities.SHARED_RANDOM = Once()
  }

  private fun numbers(
      entityClass: String = Entities::class.java.name,
      shared: List<() -> Unit> = emptyList(),
  ) = RandomNumbers(logger, entityClass, shared)

  @Test
  fun `two servers from one snapshot give their entities different numbers`() {
    val drawn =
        List(2) {
          restore()
          numbers().renew()
          Entities.SHARED_RANDOM.nextLong()
        }

    assertNotEquals(drawn[0], drawn[1])
    assertTrue(Once().nextLong() !in drawn, "the snapshot's own")
    assertEquals(emptyList<String>(), warnings)
  }

  @Test
  fun `seeds once, as Paper ignores and reports a second seed`() {
    val numbers = numbers()
    repeat(3) { numbers.renew() }

    assertEquals(1, (Entities.SHARED_RANDOM as Once).seeds.size)
  }

  @Test
  fun `moves on what cannot be seeded, and never by the same number`() {
    val draws =
        List(5) {
          var count = 0
          val numbers = numbers(shared = listOf { count++ })
          numbers.renew()
          val first = count
          numbers.renew()
          assertEquals(first, count, "only once")
          count
        }

    assertTrue(draws.distinct().size > 1, "$draws")
  }

  @ParameterizedTest
  @ValueSource(strings = ["no.such.Entity", "java.lang.String"])
  fun `says so when this Paper has no such generator, and renews the others`(missing: String) {
    var count = 0
    val draw = { count++ }
    // Each could draw zero numbers by chance, but not all of them.
    numbers(missing, shared = List(5) { { draw() } }).renew()

    assertTrue(warnings.single().contains("random numbers could not be renewed"), "$warnings")
    assertTrue(count > 0)
  }

  @Test
  fun `the generators of the JVM are there`() {
    RandomNumbers(logger, Entities::class.java.name).renew()

    assertEquals(emptyList<String>(), warnings)
  }

  /** Stands in for Paper's `Entity`. */
  object Entities {
    @JvmField var SHARED_RANDOM: Random = Once()
  }

  /** Like Paper's, it can only be reached by its methods, since its class is not public. */
  private class Once : Random(SNAPSHOT) {
    val seeds = mutableListOf<Long>()

    override fun setSeed(seed: Long) {
      super.setSeed(seed)
      // `Random` seeds itself before there is a list.
      @Suppress("UNNECESSARY_SAFE_CALL") seeds?.add(seed)
    }
  }

  private companion object {
    const val SNAPSHOT = 1L
  }
}
