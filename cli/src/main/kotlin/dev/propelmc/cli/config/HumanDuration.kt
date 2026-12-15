package dev.propelmc.cli.config

/**
 * A duration as Propel writes it: whole numbers with a unit, largest unit first, none twice
 * (`250ms`, `1m30s`, `7d`). Displayed in that form, so every spelling of a duration is written the
 * same way.
 */
@JvmInline
value class HumanDuration(val millis: Long) {
  override fun toString(): String {
    if (millis == 0L) return "0s"
    var rest = millis
    return buildString {
      for ((unit, size) in UNITS) {
        if (rest >= size) append(rest / size).append(unit)
        rest %= size
      }
    }
  }

  companion object {
    private val UNITS =
        listOf("d" to 86_400_000L, "h" to 3_600_000L, "m" to 60_000L, "s" to 1_000L, "ms" to 1L)
    private val PATTERN = Regex("""(?:(\d+)d)?(?:(\d+)h)?(?:(\d+)m(?!s))?(?:(\d+)s)?(?:(\d+)ms)?""")

    /** Null when [text] is not such a duration, or too long to count in milliseconds. */
    fun parse(text: String): HumanDuration? {
      val parts = PATTERN.matchEntire(text)?.groupValues?.drop(1) ?: return null
      if (parts.all { it.isEmpty() }) return null
      return try {
        UNITS.zip(parts)
            .filter { (_, count) -> count.isNotEmpty() }
            .fold(0L) { sum, (unit, count) ->
              Math.addExact(sum, Math.multiplyExact(count.toLong(), unit.second))
            }
            .let(::HumanDuration)
      } catch (_: ArithmeticException) {
        null
      } catch (_: NumberFormatException) {
        null
      }
    }
  }
}
