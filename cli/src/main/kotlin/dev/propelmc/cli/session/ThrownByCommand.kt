package dev.propelmc.cli.session

/**
 * An exception that a console command threw. **Mirrors `thrown` in `src/logscan.rs` of
 * `propelmc/propel-box`: change both.**
 *
 * It is told by the stack trace that a server logs for it, and by the command itself, which each
 * server names in what it says before the first frame. A trace without it is of a task, or of what
 * a plugin caught and logged. Fabric logs no trace at all, so nothing is found there.
 */
internal data class ThrownByCommand(
    /** The exception behind all the others, with its message. */
    val exception: String,
    /** Where it was: the first lines of its trace that are not Java's own. */
    val place: List<String>,
) {
  companion object {
    private const val SHOWN_FRAMES = 3
    private const val MAX_LENGTH = 500
    private val JAVAS_OWN = listOf("java.", "javax.", "jdk.", "sun.")
    private val MAY_HAVE_TRACE = setOf("WARN", "WARNING", "ERROR", "SEVERE", "FATAL")

    /** What [command] threw, as [lines] tell, which the server has logged since. */
    fun of(lines: List<String>, command: String): ThrownByCommand? {
      // The console takes it with or without the slash.
      val typed =
          command.trim().removePrefix("/").ifEmpty {
            return null
          }
      return entriesOf(lines).firstNotNullOfOrNull { logged ->
        val said = logged.takeWhile { !FRAME.containsMatchIn(it) }
        val names = isAbout(said.firstOrNull(), typed) || said.drop(1).any { invokes(it, typed) }
        if (said.size < logged.size && names) from(logged, said) else null
      }
    }

    /** Whether the last entry of [lines] may go on after them: that is how traces are logged. */
    fun mayGoOn(lines: List<String>): Boolean {
      val entry = lines.lastOrNull(LOG_STAMP::containsMatchIn) ?: return false
      return LOG_HEAD.find(entry)?.groupValues?.last() in MAY_HAVE_TRACE
    }

    /** Whether [head] ends with the command as somebody [typed] it: `… /shop`, `… "shop"`. */
    private fun isAbout(head: String?, typed: String): Boolean {
      val quoted = listOf("\"", "'").flatMap { listOf("$it$typed$it", "$it/$typed$it") }
      return (quoted + " /$typed").any { head.orEmpty().trimEnd().endsWith(it) }
    }

    /** Whether an exception says that it is of the command, and not of a longer one. */
    private fun invokes(line: String, typed: String): Boolean {
      val after = line.substringAfter(" command $typed", missingDelimiterValue = "?")
      return after.isEmpty() || after.startsWith(" for ")
    }

    private fun from(logged: List<String>, said: List<String>): ThrownByCommand {
      // Without a cause it is what comes after the line with the time.
      val own = logged.drop(if (said.size > 1) 1 else 0)
      val root = rootOf(own)
      val frames = root.filter { line ->
        val code = FRAME.find(line)?.groupValues?.last()
        code != null && JAVAS_OWN.none(code::startsWith)
      }
      val exception = root.first().removePrefix(CAUSED_BY).take(MAX_LENGTH)
      return ThrownByCommand(exception, frames.take(SHOWN_FRAMES))
    }
  }
}
