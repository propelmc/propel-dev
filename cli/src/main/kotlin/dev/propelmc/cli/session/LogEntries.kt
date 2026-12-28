package dev.propelmc.cli.session

/**
 * How each line of a server's log begins that is not part of the one before: `[12:00:00 INFO]: ` on
 * Paper, `[12:00:00] [main/INFO]: ` on Fabric.
 */
internal val LOG_STAMP = Regex("""^\[\d+:\d+:\d+[ \]]""")

/** The stamp with the level, which is its group. */
internal val LOG_HEAD = Regex("""^\[[\d:]+(?: |] \[[^]]*/)([A-Z]+)]:? """)

/**
 * One call of a stack trace, and as its group the code. A jar or a module may stand before the
 * class, and a jar at the end.
 */
internal val FRAME = Regex("""^\s+at (?:\S*/)?([^\s/(]+\([^)]*\))""")

internal const val CAUSED_BY = "Caused by: "

/**
 * The entries of a log: each line that [isNew], with those after it that are not, such as a stack
 * trace. The first line is always one.
 */
internal fun entriesOf(
    lines: List<String>,
    isNew: (String) -> Boolean = LOG_STAMP::containsMatchIn,
): List<List<String>> {
  val entries = mutableListOf<MutableList<String>>()
  for (line in lines) {
    if (entries.isEmpty() || isNew(line)) entries += mutableListOf(line) else entries.last() += line
  }
  return entries
}

/** The part of [trace] about the exception that all others in it go back to. */
internal fun rootOf(trace: List<String>): List<String> =
    trace.drop(trace.indexOfLast { it.startsWith(CAUSED_BY) }.coerceAtLeast(0))
