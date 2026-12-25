package dev.propelmc.cli.commands

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.CliktError
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.GroupableOption
import com.github.ajalt.clikt.core.MultiUsageError
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.core.UsageError
import com.github.ajalt.clikt.core.parse
import com.github.ajalt.clikt.output.ParameterFormatter
import com.github.ajalt.clikt.parameters.groups.OptionGroup
import com.github.ajalt.clikt.parameters.groups.provideDelegate
import com.github.ajalt.clikt.parameters.options.counted
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.options.versionOption
import dev.propelmc.cli.Versions
import dev.propelmc.cli.propel.PropelApiException
import dev.propelmc.cli.propel.PropelEnvironment
import dev.propelmc.cli.ui.PromptCancelledException
import dev.propelmc.cli.ui.TerminalUI

/**
 * What all commands of Propel's modules do alike (`docs/module-contract.md` of `propelmc/propel`):
 * the [CommonOptions], before and after the subcommand, and how a command ends that comes to
 * nothing. It throws a [CommandFailed], which goes to stderr as text or as JSON, and decides the
 * exit code.
 */
internal abstract class PropelCommand(
    name: String,
    protected val ui: TerminalUI,
    protected val environment: PropelEnvironment,
) : CliktCommand(name) {
  private val common by CommonOptions()
  /** The whole command line, for the outermost command alone. */
  protected var arguments = emptyList<String>()
    private set

  /** Whether it answers in JSON when asked to. Whoever asks another one for that is told no. */
  protected open val answersInJson: Boolean
    get() = false

  protected val inJson: Boolean
    get() = environment.json

  init {
    versionOption(Versions.propelDev(), message = { "propel-dev $it" })
  }

  /**
   * What `main` runs. Arguments that nothing takes end as everything else that is wrong with a
   * command does, for scripts to tell.
   */
  fun parseArguments(args: List<String>) {
    arguments = args
    try {
      parse(args)
    } catch (e: UsageError) {
      // It never came to writing the options down.
      if (CommonOptions.JSON in args.takeWhile { it != "--" }) {
        environment.set(PropelEnvironment.JSON, "1")
      }
      // Several at once come in one that belongs to no command.
      val all = listOf(e) + (e as? MultiUsageError)?.errors.orEmpty()
      val context = all.firstNotNullOfOrNull { it.context } ?: currentContext
      val message = e.formatMessage(context.localization, ParameterFormatter.Plain)
      end(
          CommandFailed(
              INVALID,
              message.replaceFirstChar(Char::uppercase),
              listOf("Run '${nameOf(context)} --help' for the options"),
          )
      )
    }
  }

  /** The work of the command. */
  protected abstract fun act()

  final override fun run() {
    // The command that this is a subcommand of has done the same with those before it.
    common.writeTo(environment)
    ui.quiet = environment.quiet
    ui.verbose = environment.verbose > 0
    try {
      actOrMakeWay()
    } catch (e: CommandFailed) {
      end(e)
    } catch (_: PromptCancelledException) {
      ui.cancelled()
      throw ProgramResult(ExitCodes.of(CANCELLED))
    } catch (e: CliktError) {
      throw e // The exit code of an answer, or a help text.
    } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
      end(unexpected(e))
    } finally {
      if (!inJson) ui.endView()
    }
  }

  private fun actOrMakeWay() {
    val subcommand = currentContext.invokedSubcommand
    if (subcommand != null) return refuseOwnOptions(subcommand.commandName)
    if (inJson && !answersInJson)
        throw CommandFailed(INVALID, "'${nameOf(currentContext)}' has no JSON output")
    act()
  }

  /** One of its own before [subcommand] would do nothing, and nobody would know. */
  private fun refuseOwnOptions(subcommand: String) {
    val own =
        registeredOptions()
            .filter { (it as? GroupableOption)?.parameterGroup !== common }
            .flatMap { it.names }
    val before = arguments.takeWhile { it != subcommand }
    val lost = before.map { it.substringBefore('=') }.firstOrNull { it in own } ?: return
    val name = nameOf(currentContext)
    val hint = "Run '$name $subcommand --help' for the options"
    throw CommandFailed(INVALID, "$lost is for '$name' alone, without '$subcommand'", listOf(hint))
  }

  private fun nameOf(context: Context) = context.commandNameWithParents().joinToString(" ")

  /** Says why the command came to nothing, and ends it. */
  private fun end(failure: CommandFailed): Nothing {
    if (inJson) {
      echo(failure.toJson(), err = true)
      ui.log(failure.message)
    } else {
      ui.block {
        error(failure.message)
        failure.lines.forEach(::status)
        failure.hints.forEach(::status)
      }
      ui.endView()
    }
    throw ProgramResult(ExitCodes.of(failure.code))
  }

  private companion object {
    const val INVALID = PropelApiException.INVALID_ARGUMENT
  }
}

/** Each means the same as its variable ([PropelEnvironment]), and wins over it. */
internal class CommonOptions : OptionGroup("Common options") {
  private val json by
      option("--json", help = "Answer in JSON, on one line. Not every command does").flag()
  private val quiet by option("-q", "--quiet", help = "Only results, warnings and errors").flag()
  private val verbose by
      option("-v", "--verbose", help = "Also what the runtime says of an error").counted()
  private val host by
      option("--host", metavar = "URL", help = "Use the runtime at this address, not your own")

  /** One that was not given leaves what is there. */
  fun writeTo(environment: PropelEnvironment) {
    if (json) environment.set(PropelEnvironment.JSON, "1")
    if (quiet) environment.set(PropelEnvironment.QUIET, "1")
    if (verbose > 0) environment.set(PropelEnvironment.VERBOSE, "$verbose")
    host?.let { environment.set(PropelEnvironment.HOST, it) }
  }

  companion object {
    const val JSON = "--json"
  }
}
