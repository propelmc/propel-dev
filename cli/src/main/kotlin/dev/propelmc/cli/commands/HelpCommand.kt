package dev.propelmc.cli.commands

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.NoSuchSubcommand
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.arguments.optional

/** `help` is `--help`, and `help new` is `new --help`. */
internal class HelpCommand(private val runProgram: (List<String>) -> Unit) :
    CliktCommand(name = "help") {
  private val command by argument("COMMAND", help = "The command to explain").optional()

  override fun help(context: Context) = "Print this help, or that of a command"

  override fun run() {
    val names = checkNotNull(currentContext.parent).command.registeredSubcommandNames()
    // Clikt would explain the program instead.
    command?.let { if (it !in names) throw NoSuchSubcommand(it) }
    runProgram(listOfNotNull(command, "--help"))
  }
}
