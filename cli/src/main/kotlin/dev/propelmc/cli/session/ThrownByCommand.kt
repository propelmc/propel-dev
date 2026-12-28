package dev.propelmc.cli.session

/**
 * An exception that a console command threw. **Mirrors `thrown` in `src/logscan.rs` of
 * `propelmc/propel-box`.**
 *
 * It is told by the stack trace that the server logs for it, and by nothing that a server words in
 * its own way: each names the command in what it says before the first frame. A trace that does not
 * is somebody else's: of a task, or of what a plugin caught and logged.
 */
internal data class ThrownByCommand(
    /** The exception behind all the others, with its message. */
    val exception: String,
    /** Where it was: the first lines of its trace. */
    val place: List<String>,
) {
  companion object {
    private const val CAUSED_BY = "Caused by: "
    private const val SHOWN_FRAMES = 3
    private val FRAME = Regex("""^\s+(at |\.\.\. )""")
    private val EXCEPTION = Regex("""^([\w$]+\.)+[\w$]*(Exception|Error)(:|$)""")

    /** The time, and the name of who logged it. */
    private val HEAD = Regex("""^(\[[^]]*][: ]*)+""")

    /** What [command] threw, as [lines] tell, which the server has logged since. */
    fun of(lines: List<String>, command: String): ThrownByCommand? {
      // The console takes it with or without the slash.
      val words = Regex.escape(command.trim().removePrefix("/"))
      val name = Regex("""(?<![\w-])$words(?![\w-])""")
      return loggedAtOnce(lines).firstNotNullOfOrNull { logged ->
        val said = logged.takeWhile { !FRAME.containsMatchIn(it) }
        // `--expect` can end the answer before the first frame, right after the exception.
        val isTrace = said.size < logged.size || said.any(EXCEPTION::containsMatchIn)
        val isOurs = said.any { name.containsMatchIn(it.replaceFirst(HEAD, "")) }
        if (isTrace && isOurs) from(logged, said) else null
      }
    }

    private fun from(logged: List<String>, said: List<String>): ThrownByCommand {
      val cause = logged.indexOfLast { it.startsWith(CAUSED_BY) }
      // Without a cause it is what comes after the line with the time.
      val at = if (cause >= 0) cause else (said.size - 1).coerceIn(0, 1)
      val exception = logged[at].removePrefix(CAUSED_BY)
      val frames = logged.drop(at + 1).filter(FRAME::containsMatchIn).take(SHOWN_FRAMES)
      return ThrownByCommand(exception, frames)
    }

    /** Each line with a time in front, and those after it without. */
    private fun loggedAtOnce(lines: List<String>): List<List<String>> {
      val all = mutableListOf<MutableList<String>>()
      for (line in lines) {
        if (all.isEmpty() || LOG_STAMP.containsMatchIn(line)) all += mutableListOf(line)
        else all.last() += line
      }
      return all
    }
  }
}
