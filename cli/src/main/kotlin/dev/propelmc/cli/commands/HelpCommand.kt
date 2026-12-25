package dev.propelmc.cli.commands

import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.NoSuchSubcommand
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.arguments.optional
import dev.propelmc.cli.propel.PropelEnvironment
import dev.propelmc.cli.ui.TerminalUI

/** `help` is `--help`, and `help new` is `new --help`. */
internal class HelpCommand(
    ui: TerminalUI,
    environment: PropelEnvironment,
    private val runProgram: (List<String>) -> Unit,
) : PropelCommand("help", ui, environment) {
  /** It is text all the same, as `--help` is with `--json`. */
  override val answersInJson = true

  private val command by argument("COMMAND", help = "The command to explain").optional()

  override fun help(context: Context) = "Print this help, or that of a command"

  override fun act() {
    val names = checkNotNull(currentContext.parent).command.registeredSubcommandNames()
    // Clikt would explain the program instead.
    command?.let { if (it !in names) throw NoSuchSubcommand(it) }
    runProgram(listOfNotNull(command, "--help"))
  }
}
