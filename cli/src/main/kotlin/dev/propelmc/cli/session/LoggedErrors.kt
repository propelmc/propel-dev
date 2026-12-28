package dev.propelmc.cli.session

import dev.propelmc.cli.ipc.NotRunning

/**
 * Finds out why a plugin does not run, by the [lines] that its server has logged. Paper has the
 * exception nowhere else, and names the plugin in the line before it.
 */
internal class LoggedErrors(private val lines: List<String>) {

  /** The error as Java words it, in one line, or null when there is none of [plugin]. */
  fun of(plugin: NotRunning): String? {
    val root = rootOf(traceOf(plugin))
    return root.firstOrNull()?.removePrefix(CAUSED_BY)?.let(::shorten)
  }

  /**
   * Where in the code of [packages] the error of [plugin] came from, such as
   * `me.dev.shop.Shop.onEnable(Shop.java:22)`. Null when it never was there.
   */
  fun placeOf(plugin: NotRunning, packages: List<String>): String? {
    val trace = traceOf(plugin)
    return placeIn(rootOf(trace), packages) ?: placeIn(trace, packages)
  }

  /** All that was logged of the error of [plugin]. */
  private fun traceOf(plugin: NotRunning): List<String> {
    val announcement = announcementOf(plugin)
    // The last one: a server that was started twice has failed at it twice.
    val at = lines.indexOfLast(announcement::containsMatchIn)
    if (at < 0) return emptyList()
    return lines.drop(at + 1).takeWhile { !LOG_STAMP.containsMatchIn(it) }
  }

  private fun placeIn(trace: List<String>, packages: List<String>): String? =
      trace
          .mapNotNull { FRAME.find(it)?.groupValues?.get(1) }
          .firstOrNull { place -> packages.any { place.startsWith("$it.") } }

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
    const val MAX_LENGTH = 200
  }
}
