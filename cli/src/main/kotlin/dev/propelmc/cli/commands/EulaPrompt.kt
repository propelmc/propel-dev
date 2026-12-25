package dev.propelmc.cli.commands

import dev.propelmc.cli.propel.PropelApiException
import dev.propelmc.cli.ui.InteractivePrompts

internal const val EULA_URL = "https://aka.ms/MinecraftEULA"

/** The same line in all of Propel's modules. */
internal const val EULA_HINT =
    "Accept it ($EULA_URL) with --eula, or with eula = true in propel.toml"

/** What is left to do before the first start of a project whose `propel.toml` says no. */
internal const val EULA_REMINDER =
    "Before the first start, accept the Minecraft EULA ($EULA_URL): set eula = true in propel.toml"

/** Asks once. "Not now" comes first: an accidental Enter accepts nothing. */
internal fun InteractivePrompts.askForEula(): Boolean =
    select("Do you accept the Minecraft EULA?", listOf("Not now", "Yes, I accept"), EULA_URL) == 1

internal fun eulaNotAccepted() =
    CommandFailed(
        PropelApiException.RECIPE_INVALID,
        "The Minecraft EULA isn't accepted",
        listOf(EULA_HINT),
    )
