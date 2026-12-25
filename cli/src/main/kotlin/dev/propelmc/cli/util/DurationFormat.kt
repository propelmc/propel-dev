package dev.propelmc.cli.util

import java.time.Duration
import java.util.Locale

private const val FORMAT_THRESHOLD_MS = 1000

/** Formats a millisecond duration as "123ms" below one second, or "1.2s" at or above. */
internal fun formatDurationMs(ms: Long): String =
    if (ms >= FORMAT_THRESHOLD_MS) "%.1fs".format(Locale.US, ms / FORMAT_THRESHOLD_MS.toDouble())
    else "${ms}ms"

/** How long ago something was, in its two largest units: "42s", "3m12s", "2d3h". */
internal fun formatAge(ms: Long): String {
  val seconds = (ms / FORMAT_THRESHOLD_MS).coerceAtLeast(0)
  var rest = seconds
  val parts = UNITS.map { (unit, size) -> (rest / size to unit).also { rest %= size } }
  val first = parts.indexOfFirst { it.first > 0 }.takeIf { it >= 0 } ?: return "0s"
  return parts
      .drop(first)
      .take(2)
      .filter { it.first > 0 }
      .joinToString("") { "${it.first}${it.second}" }
}

private val UNITS =
    listOf(
        "d" to Duration.ofDays(1).seconds,
        "h" to Duration.ofHours(1).seconds,
        "m" to Duration.ofMinutes(1).seconds,
        "s" to 1L,
    )
