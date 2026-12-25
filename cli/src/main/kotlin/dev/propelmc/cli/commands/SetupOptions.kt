package dev.propelmc.cli.commands

import com.github.ajalt.clikt.core.ParameterHolder
import com.github.ajalt.clikt.parameters.options.convert
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import dev.propelmc.cli.config.ServerSource

private val PAPER =
    Regex("""(?:paper@)?(\d+\.\d+(?:\.\d+)?(?:-(?:pre|rc)-?\d+)?)(?:#([1-9]\d{0,8}))?""")

/** `--paper`: a Minecraft version, alone or as `propel.toml` has it, with or without a build. */
internal fun ParameterHolder.paperOption(help: String) =
    option("--paper", help = help, metavar = "version").convert {
      val (version, build) =
          PAPER.matchEntire(it)?.destructured
              ?: fail("\"$it\" is not a version of Paper, like 1.21.11 or paper@1.21.11")
      ServerSource.Managed(version, build.toLongOrNull())
    }

/** `--eula`, which stands for the user's own word. */
internal fun ParameterHolder.eulaOption() =
    option("--eula", help = "Accept the Minecraft EULA ($EULA_URL)").flag()

/** `--warm`, for the commands that set up a project. [WarmUp.afterSetup] does it. */
internal fun ParameterHolder.warmOption() =
    option("--warm", help = "Prepare the base server now, so that the first start is faster").flag()
