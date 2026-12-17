package dev.propelmc.cli.commands

import com.github.ajalt.clikt.core.ParameterHolder
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.options.validate

private val PAPER_VERSION = Regex("""\d+\.\d+(\.\d+)?(-(pre|rc)-?\d+)?""")

/** `--paper`, for the commands that take a Minecraft version. */
internal fun ParameterHolder.paperOption(help: String) =
    option("--paper", help = help).validate {
      require(PAPER_VERSION.matches(it)) { "\"$it\" is not a Minecraft version, like 1.21.11" }
    }

/** `--eula`, which stands for the user's own word. */
internal fun ParameterHolder.eulaOption() =
    option("--eula", help = "Accept the Minecraft EULA ($EULA_URL)").flag()

/** `--warm`, for the commands that set up a project. [WarmUp.afterSetup] does it. */
internal fun ParameterHolder.warmOption() =
    option("--warm", help = "Prepare the base server now, so that the first start is faster").flag()
