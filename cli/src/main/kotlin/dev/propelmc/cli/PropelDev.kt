package dev.propelmc.cli

import com.github.ajalt.clikt.completion.completionOption
import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.context
import com.github.ajalt.clikt.core.main
import com.github.ajalt.clikt.core.subcommands
import com.github.ajalt.clikt.output.MordantHelpFormatter
import com.github.ajalt.clikt.parameters.options.versionOption
import com.github.ajalt.mordant.rendering.TextColors
import com.github.ajalt.mordant.rendering.TextStyles
import dev.propelmc.cli.commands.CreateCommand
import dev.propelmc.cli.commands.DevCommand
import dev.propelmc.cli.ui.AnsiTerminal
import dev.propelmc.cli.ui.InteractivePrompts
import dev.propelmc.cli.ui.TerminalUI

/**
 * The `propel-dev` program. Users reach it through `propel`, which passes `propel dev …` and
 * `propel create …` on to it, so that is how its output names the commands.
 */
internal class PropelDev(
    private val ui: TerminalUI,
    prompts: InteractivePrompts,
    dev: DevCommand = DevCommand(ui, prompts),
) : CliktCommand(name = "propel-dev") {
  override val invokeWithoutSubcommand = true

  init {
    context {
      helpFormatter = { ctx ->
        object : MordantHelpFormatter(ctx) {
          override fun styleSectionTitle(title: String) = (TextColors.cyan + TextStyles.bold)(title)

          override fun styleUsageTitle(title: String) = (TextColors.cyan + TextStyles.bold)(title)

          override fun styleOptionName(name: String) = TextColors.brightWhite(name)

          override fun styleSubcommandName(name: String) = TextColors.brightWhite(name)

          override fun styleMetavar(metavar: String) = TextColors.cyan(metavar)
        }
      }
    }
    versionOption(Versions.propelDev(), message = { "propel-dev $it" })
    completionOption()
    subcommands(dev, CreateCommand(ui, prompts))
  }

  override fun help(context: Context) = "Live development of Minecraft plugins, on Propel"

  override fun aliases() = mapOf("new" to listOf("create"))

  override fun run() {
    if (currentContext.invokedSubcommand != null) return
    ui.header(Versions.propelDev())
    ui.block {
      info("dev", "Start the dev server and reload on every save")
      info("dev init", "Add Propel Dev to an existing project")
      info("dev clean", "Delete the dev world")
      info("dev warm", "Prepare the base server ahead of the first start")
      info("create", "Create a new plugin project")
      blank()
      status("Run 'propel dev --help' for the options")
    }
    ui.endView()
  }
}

fun main(args: Array<String>) {
  // The one terminal of the process: everything that reads or prints goes through these.
  val terminal = AnsiTerminal()
  val prompts = InteractivePrompts(terminal)
  // Should the JVM exit while a prompt has the terminal in raw mode.
  Runtime.getRuntime()
      .addShutdownHook(Thread({ prompts.restoreTerminalIfNeeded() }, "terminal-restore"))
  PropelDev(TerminalUI(terminal), prompts).main(args)
}
