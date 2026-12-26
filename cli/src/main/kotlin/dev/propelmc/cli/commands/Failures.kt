package dev.propelmc.cli.commands

import com.google.gson.GsonBuilder
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import dev.propelmc.cli.config.PropelToml
import dev.propelmc.cli.config.PropelTomlException
import dev.propelmc.cli.config.PropelTomlReader
import dev.propelmc.cli.config.UnsupportedRecipeException
import dev.propelmc.cli.gradle.ProjectFiles
import dev.propelmc.cli.propel.InvalidPropelHostException
import dev.propelmc.cli.propel.PropelApiException
import dev.propelmc.cli.propel.PropelProtocolException
import dev.propelmc.cli.propel.PropelTooOldException
import dev.propelmc.cli.propel.PropelUnreachableException
import dev.propelmc.cli.server.LocalInputException
import dev.propelmc.cli.session.ServerStartException
import dev.propelmc.cli.world.WorldException
import java.io.File
import java.io.IOException

/**
 * Why a command came to nothing, which ends it. [message] says what is wrong, and [hints] what to
 * do about it. Between them stand the [lines] that a server, a build or a check has to say. [code]
 * is one of Propel's error codes, or of the few that only its modules have, and decides the exit
 * code ([ExitCodes]). A program gets all of it as JSON, with the [details] for it.
 */
internal open class CommandFailed(
    val code: String,
    override val message: String,
    val hints: List<String> = emptyList(),
    val lines: List<String> = emptyList(),
    val details: JsonObject = JsonObject(),
    val isRetryable: Boolean = code == PropelApiException.DAEMON_UNREACHABLE,
) : Exception(message) {
  /** Keeps what led to it, for whoever looks for the reason in here. */
  fun because(cause: Exception) = apply { initCause(cause) }

  /** As every module of Propel prints it, on one line. */
  fun toJson(): String {
    val error =
        JsonObject().apply {
          addProperty("code", code)
          addProperty("message", message)
          addProperty("retryable", isRetryable)
          if (!details.isEmpty) add("details", details)
          hints.firstOrNull()?.let { addProperty("hint", it) }
        }
    return gson.toJson(JsonObject().apply { add("error", error) })
  }

  companion object {
    private val gson = GsonBuilder().disableHtmlEscaping().create()
    private const val SHOWN_LINES = 15

    /** What to show of the [output] of a server or a build. A list of problems is shown whole. */
    fun lastOf(output: List<String>) = output.takeLast(SHOWN_LINES)
  }
}

/** What went wrong, as the user is told: the [headline], and below it what to do about it. */
internal class Failure(val headline: String, val hints: List<String> = emptyList())

/** The project's recipe, or null without one. Ends the command when it is of no use. */
internal fun readRecipe(projectDir: File): PropelToml? =
    try {
      PropelTomlReader.readProject(projectDir)
    } catch (e: PropelTomlException) {
      throw refused(e)
    } catch (e: IOException) {
      val problem = "${PropelToml.FILE_NAME} cannot be read: ${e.message}"
      throw CommandFailed(PropelApiException.RECIPE_INVALID, problem)
    }

/** Every problem of a recipe that Propel would refuse, as the runtime itself lists them. */
internal fun refused(e: PropelTomlException) =
    CommandFailed(
        PropelApiException.RECIPE_INVALID,
        e.headline,
        lines = e.problems,
        details = JsonObject().apply { add("problems", jsonOf(e.problems)) },
    )

/** Ends a command that is for a plugin, where there is none. */
internal fun requirePlugin(directory: File) {
  val problem =
      when {
        !ProjectFiles.isGradleProject(directory) -> "There is no Gradle project in this directory"
        ProjectFiles.isAbovePlugins(directory) -> "There is no plugin in this project"
        else -> return
      }
  throw CommandFailed(PropelApiException.NOT_FOUND, problem, ProjectFiles.wayOut(directory))
}

internal fun jsonOf(lines: List<String>) = JsonArray().apply { lines.forEach(::add) }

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
    verbose: Boolean,
    os: String = System.getProperty("os.name", ""),
): Failure {
  val own = e.message ?: e.javaClass.simpleName
  val failure =
      when (e) {
        is PropelTooOldException -> Failure(PropelTooOldException.MESSAGE, listOf(UPDATE))
        is PropelProtocolException -> Failure(own, listOf(UPDATE))
        is PropelUnreachableException ->
            Failure(own, listOf(if (e.isInstalled) DOCTOR else INSTALL))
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

/** The same for a command that ends with it. */
internal fun commandFailed(e: IOException, verbose: Boolean): CommandFailed {
  val failure = failureOf(e, verbose)
  val ofRuntime = e as? PropelApiException
  return CommandFailed(
      errorCodeOf(e),
      failure.headline,
      failure.hints,
      ofRuntime
          ?.let {
            CommandFailed.lastOf(it.serverLog) + it.problems + CommandFailed.lastOf(it.output)
          }
          .orEmpty(),
      ofRuntime?.details ?: JsonObject(),
      ofRuntime?.retryable ?: (e is PropelUnreachableException),
  )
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

/** The user has ended it, or said no to what it asked. */
internal const val CANCELLED = "cancelled"

/** What an error of Propel's that is about the runtime itself comes to. */
private fun runtimeFailure(e: PropelApiException, os: String): Failure? =
    when (e.code) {
      PropelApiException.DAEMON_UNREACHABLE,
      PropelApiException.UNAUTHORIZED ->
          Failure("The Propel runtime doesn't answer", listOf(DOCTOR))
      PropelApiException.KVM_ENTRY_FAILED ->
          Failure("The Propel runtime could not start a server on this machine", listOf(DOCTOR))
      PropelApiException.ENV_UNSUPPORTED ->
          Failure("The Propel runtime can't do this on this machine", listOf(DOCTOR))
      PropelApiException.VERSION_MISMATCH ->
          Failure("The Propel runtime and Propel Dev don't fit together", listOf(UPDATE))
      PropelApiException.NOT_IMPLEMENTED ->
          Failure("This Propel runtime can't do this yet", listOf(UPDATE))
      PropelApiException.CAPACITY_EXHAUSTED ->
          Failure("Propel has no room for another server", listOf(roomHint(e, os)))
      PropelApiException.IN_USE ->
          Failure("Propel is still busy with it", listOf("Try again once it is done"))
      PropelApiException.DOWNLOAD_FAILED ->
          // Not for a file that isn't there, which another try doesn't find either.
          if (e.retryable) Failure(e.message.orEmpty(), listOf(NETWORK)) else null
      else -> null
    }

private fun roomHint(e: PropelApiException, os: String): String =
    when {
      e.isOutOfSlots -> STOP_OTHERS
      e.isOutOfVmDisk && isMac(os) ->
          "Free disk space in Propel's VM, or run 'propel update', which does without that VM"
      e.isOutOfDisk -> "Free disk space on this machine"
      else -> memoryHint(os)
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

private const val NETWORK = "Try again. Is the network up?"
private const val STOP_OTHERS = "Stop other Propel servers"

internal const val DOCTOR = "Run 'propel doctor' to see what is wrong"
internal const val INSTALL = "Install it with 'propel install dev'"
internal const val UPDATE = "Run 'propel update'"
