package dev.propelmc.cli.gradle

import dev.propelmc.cli.ui.TerminalUI
import java.io.File
import java.net.URLDecoder

internal data class CompileError(val file: String, val line: Int, val message: String)

/** Why a build of [projectDir] failed, out of all that Gradle has printed: [output]. */
internal class BuildErrors(private val projectDir: File, private val output: String) {

  /**
   * Shows the compile errors, or else what Gradle says went wrong. Answers what it has shown,
   * without what it looks like. [cause] is for a Gradle that didn't get to say anything.
   */
  fun show(ui: TerminalUI, cause: String): List<String> {
    val errors = compileErrors(output)
    val shown =
        if (errors.isEmpty()) {
          val reason = whatWentWrong(output).ifEmpty { listOf(cause) }
          ui.buildError("Gradle", null, reason.joinToString("\n"))
          reason
        } else show(ui, errors)
    ui.status("The whole output: $LOG_FILE")
    return shown
  }

  private fun show(ui: TerminalUI, errors: List<CompileError>): List<String> {
    val shown =
        errors.take(MAX_ERRORS).map { error ->
          val file = displayPath(error.file)
          ui.buildError(file, error.line, error.message)
          "$file:${error.line}: ${error.message}"
        }
    if (errors.size <= MAX_ERRORS) return shown
    val more = "... and ${errors.size - MAX_ERRORS} more errors"
    ui.status(more)
    return shown + more
  }

  /** A file of this project by its path in it, any other as the compiler named it. */
  private fun displayPath(file: String): String {
    val path = File(file)
    return listOf(projectDir.absoluteFile.normalize(), projectDir.canonicalFile)
        .firstOrNull { path.startsWith(it) }
        ?.let { path.relativeTo(it).invariantSeparatorsPath } ?: file
  }

  companion object {
    /** What the last build printed, in the project's directory. */
    const val LOG_FILE = ".propel/build.log"

    private const val MAX_ERRORS = 5
    private const val MAX_REASON_LINES = 20

    /** javac: `/path/Main.java:42: error: cannot find symbol`. */
    private val JAVAC_ERROR = Regex("""^\s*(.+\.java):(\d+): error: (.+)$""", RegexOption.MULTILINE)

    /** kotlinc: `e: file:///path/Main.kt:15:7 Unresolved reference 'foo'.` */
    private val KOTLINC_ERROR =
        Regex("""^\s*e: file://(.+\.kts?):(\d+):\d+:? (.+)$""", RegexOption.MULTILINE)

    /** What Gradle has a headline for: `* What went wrong:`. */
    private val HEADLINE = Regex("""\* (\w[\w ]*):""")
    private val REASONS = listOf("Where", "What went wrong")

    /** What ends the last one of these: `BUILD FAILED in 2s`, or a line between two failures. */
    private val END = Regex("""BUILD FAILED.*|={5,}|-{5,}""")

    /**
     * The compile errors in a build's output, in order and each once: Gradle prints them under the
     * failed task and again, indented, under "What went wrong".
     */
    fun compileErrors(output: String): List<CompileError> {
      val javac = JAVAC_ERROR.findAll(output).map { it to it.groupValues[1] }
      val kotlinc = KOTLINC_ERROR.findAll(output).map { it to uriPath(it.groupValues[1]) }
      return (javac + kotlinc)
          .sortedBy { (match, _) -> match.range.first }
          .map { (match, file) ->
            val (_, line, message) = match.destructured
            CompileError(file, line.toInt(), message.trim())
          }
          .distinct()
          .toList()
    }

    /** What stands under "Where" and "What went wrong", for each failure if there are several. */
    fun whatWentWrong(output: String): List<String> {
      var isReason = false
      val lines =
          output.lines().filter { line ->
            val headline = HEADLINE.matchEntire(line)?.groupValues?.get(1)
            if (headline != null || END.matches(line)) isReason = headline in REASONS
            isReason && headline == null && line.isNotBlank()
          }
      val more = "...".takeIf { lines.size > MAX_REASON_LINES }
      return lines.take(MAX_REASON_LINES).map(String::trimEnd) + listOfNotNull(more)
    }

    /** The file a `file://` URI's path names: percent-encoded, and `/C:/…` on Windows. */
    private fun uriPath(encoded: String): String {
      val windowsDrive = encoded.drop(2).startsWith(":/")
      val path = if (windowsDrive) encoded.drop(1) else encoded
      return try {
        // URLDecoder would turn a literal `+` into a space.
        URLDecoder.decode(path.replace("+", "%2B"), Charsets.UTF_8)
      } catch (_: IllegalArgumentException) {
        path
      }
    }
  }
}
