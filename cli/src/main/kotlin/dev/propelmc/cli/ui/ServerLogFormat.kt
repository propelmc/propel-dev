package dev.propelmc.cli.ui

/** `[12:34:56 INFO]: …` is how Paper writes to its console, which is what Propel streams. */
private val consoleLineRegex = Regex("""(\[[\d:]+ [A-Z]+]:) (.*)""")

/** Formats a line of the server's console, dimming the time and the level before the message. */
internal fun formatServerLine(line: String): String {
  val match = consoleLineRegex.matchEntire(line) ?: return line
  val (prefix, message) = match.destructured
  return "${Ansi.dim(prefix)} $message"
}

/**
 * What Paper has to say about how the companion does its work, in every reload. The developer can
 * do nothing about it, and would look for the reason in their own plugin.
 */
private val aboutTheCompanion =
    listOf(
        "A manual (plugin-induced) save has been detected",
        "Enabled plugin with unregistered ConfiguredPluginClassLoader",
    )

/** Whether [line] is about Propel Dev itself rather than about the server or the plugin. */
internal fun isAboutTheCompanion(line: String): Boolean =
    consoleLineRegex.matchEntire(line)?.groupValues?.last()?.let { message ->
      aboutTheCompanion.any(message::startsWith)
    } ?: false
