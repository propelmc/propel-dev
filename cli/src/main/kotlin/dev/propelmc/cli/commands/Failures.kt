package dev.propelmc.cli.commands

import com.github.ajalt.clikt.core.ProgramResult
import dev.propelmc.cli.config.PropelToml
import dev.propelmc.cli.config.PropelTomlException
import dev.propelmc.cli.config.PropelTomlReader
import dev.propelmc.cli.config.UnsupportedRecipeException
import dev.propelmc.cli.propel.InvalidPropelHostException
import dev.propelmc.cli.propel.PropelApiException
import dev.propelmc.cli.propel.PropelEnvironment
import dev.propelmc.cli.propel.PropelProtocolException
import dev.propelmc.cli.propel.PropelTooOldException
import dev.propelmc.cli.propel.PropelUnreachableException
import dev.propelmc.cli.server.LocalInputException
import dev.propelmc.cli.session.ServerStartException
import dev.propelmc.cli.ui.TerminalUI
import dev.propelmc.cli.world.WorldException
import java.io.File
import java.io.IOException

/** Ends the command with [message], and each of the [details] below it. */
internal fun TerminalUI.fail(message: String, details: List<String> = emptyList()): Nothing {
  block {
    error(message)
    details.forEach { status(it) }
  }
  throw ProgramResult(1)
}

/** The project's recipe, or null without one. Ends the command when it is of no use. */
internal fun TerminalUI.readRecipe(projectDir: File): PropelToml? =
    try {
      PropelTomlReader.readProject(projectDir)
    } catch (e: PropelTomlException) {
      fail(e.headline, e.problems)
    } catch (e: IOException) {
      fail("${PropelToml.FILE_NAME} cannot be read: $e")
    }

/** What went wrong, as the user is told: the [headline], and below it what to do about it. */
internal class Failure(val headline: String, val hints: List<String> = emptyList())

/**
 * What [e] comes to for the user. Decided by the class, Propel's error code and its details, never
 * by the runtime's words: those may name its own commands, and a user of Propel Dev has only
 * `propel`. So what is about the runtime itself is said here, with what helps: `propel doctor` when
 * it does not answer, `propel update` when it does not match, and what makes room when it has none.
 * What is about the user's recipe, server or plugins keeps Propel's words. With `-v` ([verbose])
 * the runtime's own words follow.
 */
internal fun failureOf(
    e: IOException,
    os: String = System.getProperty("os.name", ""),
    verbose: Boolean = PropelEnvironment().verbose > 0,
): Failure {
  val own = e.message ?: e.javaClass.simpleName
  val failure =
      when (e) {
        is PropelTooOldException -> Failure(PropelTooOldException.MESSAGE, listOf(UPDATE))
        is PropelProtocolException -> Failure(own, listOf(UPDATE))
        is PropelUnreachableException -> Failure(own, listOf(DOCTOR))
        is PropelApiException -> runtimeFailure(e, os) ?: Failure(own)
        else -> Failure(own)
      }
  if (!verbose) return failure
  val said =
      when {
        e is PropelTooOldException -> "It lacks ${e.missing.joinToString()}"
        own != failure.headline -> "Propel said: $own"
        else -> null
      }
  return Failure(failure.headline, failure.hints + listOfNotNull(said))
}

/** Propel's error code for [e], whether it comes from Propel or from here. */
internal fun errorCodeOf(e: Exception): String =
    when (e) {
      is PropelApiException -> e.code
      is PropelUnreachableException -> PropelApiException.DAEMON_UNREACHABLE
      is PropelProtocolException,
      is PropelTooOldException -> PropelApiException.VERSION_MISMATCH
      is InvalidPropelHostException -> PropelApiException.INVALID_ARGUMENT
      is ServerStartException -> PropelApiException.BOOT_FAILED
      // All of them are about what the recipe says or names.
      is PropelTomlException,
      is UnsupportedRecipeException,
      is LocalInputException,
      is WorldException -> PropelApiException.RECIPE_INVALID
      else -> INTERNAL
    }

/** For what is nobody's fault but Propel Dev's, or not known. */
internal const val INTERNAL = "internal"

/** What an error of Propel's that is about the runtime itself comes to. */
private fun runtimeFailure(e: PropelApiException, os: String): Failure? =
    when (e.code) {
      PropelApiException.DAEMON_UNREACHABLE,
      PropelApiException.UNAUTHORIZED -> Failure("Propel's runtime does not answer", listOf(DOCTOR))
      PropelApiException.KVM_ENTRY_FAILED ->
          Failure("Propel's runtime could not start a server on this machine", listOf(DOCTOR))
      PropelApiException.ENV_UNSUPPORTED ->
          Failure("Propel's runtime cannot do this on this machine", listOf(DOCTOR))
      PropelApiException.VERSION_MISMATCH ->
          Failure("Propel's runtime and Propel Dev do not match", listOf(UPDATE))
      PropelApiException.NOT_IMPLEMENTED ->
          Failure("Your Propel runtime cannot do this yet", listOf(UPDATE))
      PropelApiException.CAPACITY_EXHAUSTED ->
          Failure(
              "Propel has no room for another server",
              listOf(
                  when {
                    e.isOutOfSlots -> STOP_OTHERS
                    e.isOutOfVmDisk && isMac(os) ->
                        "Free disk space in Propel's VM, or run 'propel update', which does without that VM"
                    e.isOutOfDisk -> "Free disk space on this machine"
                    else -> memoryHint(os)
                  }
              ),
          )
      PropelApiException.IN_USE ->
          Failure("Propel is still busy with it", listOf("Try again once it is done"))
      else -> null
    }

/**
 * Where the memory for servers comes from on [os]. **Mirrors `propel config` (`src/commands/
 * config.rs` of `propelmc/propel`)**, which says where it is set on Windows.
 */
private fun memoryHint(os: String): String =
    when {
      // Only a runtime before 0.4 runs out of it, whose VM nothing sizes any more.
      isMac(os) -> "$STOP_OTHERS, or run 'propel update': memory is then the whole Mac's"
      os.startsWith("Windows", ignoreCase = true) ->
          "$STOP_OTHERS, or give WSL more memory in %UserProfile%\\.wslconfig"
      else -> "$STOP_OTHERS, or free memory on this machine"
    }

private fun isMac(os: String) = os.startsWith("Mac", ignoreCase = true)

private const val STOP_OTHERS = "Stop other Propel servers"

internal const val DOCTOR = "'propel doctor' says what is wrong"
internal const val UPDATE = "Run 'propel update'"
