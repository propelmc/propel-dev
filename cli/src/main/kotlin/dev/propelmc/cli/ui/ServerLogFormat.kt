package dev.propelmc.cli.ui

private val serverLineRegex = Regex("""\[[\d:]+] \[([^]]+)] (.+)""")

/** Formats a raw server log line — dimming the thread prefix if color is supported. */
internal fun formatServerLine(line: String): String {
  val match = serverLineRegex.find(line) ?: return line
  val (thread, message) = match.destructured
  return "${Ansi.dim("[$thread]")} $message"
}
