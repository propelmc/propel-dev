package dev.propelmc.cli.session

import dev.propelmc.cli.ipc.NotRunning

/**
 * How each line of a server's log begins that is not part of the one before: `[12:00:00 INFO]: ` on
 * Paper, `[12:00:00] [main/INFO]: ` on Fabric.
 */
internal val LOG_STAMP = Regex("""^\[\d+:\d+:\d+[ \]]""")

/**
 * Finds out why a plugin does not run, by the [lines] that its server has logged. Paper has the
 * exception nowhere else, and names the plugin in the line before it.
 */
internal class LoggedErrors(private val lines: List<String>) {

  /** The error as Java words it, in one line, or null when there is none of [plugin]. */
  fun of(plugin: NotRunning): String? {
    val announcement = announcementOf(plugin)
    // The last one: a server that was started twice has failed at it twice.
    val at = lines.indexOfLast(announcement::containsMatchIn)
    if (at < 0) return null
    val trace = lines.drop(at + 1).takeWhile { !LOG_STAMP.containsMatchIn(it) }
    val root = trace.lastOrNull { it.startsWith(CAUSED_BY) }?.removePrefix(CAUSED_BY)
    return (root ?: trace.firstOrNull())?.let(::shorten)
  }

  /** Paper goes by the file until there is a plugin. The companion has the plugin's name. */
  private fun announcementOf(plugin: NotRunning): Regex {
    val name = Regex.escape(plugin.name)
    if (plugin.jar == null) return Regex("Error occurred while enabling $name v")
    return Regex("Could not load ((plugin )?'([^']*/)?${Regex.escape(plugin.jar)}' in |$name$)")
  }

  /** Without the packages of its class. */
  private fun shorten(error: String): String {
    val type = error.substringBefore(':')
    val short = type.substringAfterLast('.') + error.removePrefix(type)
    return if (short.length <= MAX_LENGTH) short else short.take(MAX_LENGTH) + "..."
  }

  private companion object {
    const val CAUSED_BY = "Caused by: "
    const val MAX_LENGTH = 200
  }
}
