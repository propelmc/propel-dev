package dev.propelmc.cli.commands

import dev.propelmc.cli.ui.InteractivePrompts
import dev.propelmc.cli.ui.TerminalUI

internal const val EULA_URL = "https://aka.ms/MinecraftEULA"

/** Asks once. "Not now" comes first: an accidental Enter, or no terminal, accepts nothing. */
internal fun InteractivePrompts.askForEula(): Boolean =
    select("Do you accept the Minecraft EULA?", listOf("Not now", "Yes, I accept"), EULA_URL) == 1

/** What is left to do when the EULA was not accepted. */
internal fun TerminalUI.eulaReminder() {
  status("Before the first start, accept the Minecraft EULA ($EULA_URL):")
  status("set eula = true in propel.toml")
}
