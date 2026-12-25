package dev.propelmc.cli.session

import dev.propelmc.cli.commands.DevOptions
import dev.propelmc.cli.config.HumanDuration

/**
 * What a session was started with, as it is typed: the names of the options with their values, or
 * with nothing for one that has none. A second `propel dev --detach` goes by it, which asks for a
 * session and gets the one that runs.
 */
internal object SessionOptions {
  const val FRESH_WORLD = "--fresh-world"

  /** They say what happens as it starts, and later nobody can tell whether that still holds. */
  private val AT_THE_START = setOf(FRESH_WORLD, "--refresh")

  fun of(options: DevOptions): Map<String, String> = buildMap {
    options.port?.let { put("--port", "$it") }
    put("--mode", options.mode.name.lowercase())
    put("--debounce", "${HumanDuration(options.debounceMs)}")
    if (!options.instant) put("--no-instant", "")
    if (!options.layered) put("--no-layers", "")
    if (options.freshWorld) put(FRESH_WORLD, "")
    if (options.refreshBase) put("--refresh", "")
  }

  /** What is left of them once the first round is over. */
  fun afterTheStart(options: Map<String, String>) = options - AT_THE_START

  /** Which of the [asked] ones a session with the options [has] does not have. */
  fun missing(asked: Map<String, String>, has: Map<String, String>?): List<String> =
      asked
          .filter { (name, value) -> has?.get(name) != value }
          .map { (name, value) -> "$name $value".trimEnd() }
}
