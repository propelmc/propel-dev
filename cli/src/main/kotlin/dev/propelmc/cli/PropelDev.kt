package dev.propelmc.cli

import com.github.ajalt.clikt.parsers.CommandLineParser
import dev.propelmc.cli.commands.DevCommand
import dev.propelmc.cli.propel.PropelEnvironment
import dev.propelmc.cli.ui.AnsiTerminal
import dev.propelmc.cli.ui.InteractivePrompts
import dev.propelmc.cli.ui.TerminalUI

/**
 * The `propel-dev` program. Users reach it through `propel`, which runs `propel dev …` as
 * `propel-dev …`, so the program is [DevCommand], and its output names the commands as `propel dev
 * …`. On its own it takes the same arguments.
 */
fun main(args: Array<String>) {
  // The one terminal of the process: everything that reads or prints goes through these.
  val terminal = AnsiTerminal()
  val prompts = InteractivePrompts(terminal)
  // Should the JVM exit while a prompt has the terminal in raw mode.
  Runtime.getRuntime()
      .addShutdownHook(Thread({ prompts.restoreTerminalIfNeeded() }, "terminal-restore"))
  val ui = TerminalUI(terminal, quiet = PropelEnvironment().quiet)
  val command = DevCommand(ui, prompts)
  CommandLineParser.main(command) { command.parseArguments(args.toList()) }
}
