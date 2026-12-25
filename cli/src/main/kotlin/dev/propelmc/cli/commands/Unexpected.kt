package dev.propelmc.cli.commands

import com.google.gson.JsonObject
import java.io.IOException
import java.nio.file.FileSystemException

/**
 * What a command ends with where nobody has caught [e]. That is a file that cannot be written, or a
 * mistake of Propel Dev's, for which its place in the code is told as well.
 */
internal fun unexpected(e: Exception): CommandFailed {
  if (e is IOException) return CommandFailed(errorCodeOf(e), "Cannot go on: ${wordsOf(e)}")
  val place = e.stackTrace.take(SHOWN_CALLS).map { "at $it" }
  val details = JsonObject().apply { add("lines", jsonOf(place)) }
  return CommandFailed(
      errorCodeOf(e),
      "Propel Dev has made a mistake: $e",
      listOf(REPORT),
      place,
      details,
  )
}

/** Java's own errors about a file have its path alone for a message, and the rest in the class. */
private fun wordsOf(e: IOException): String =
    if (e is FileSystemException && e.reason == null) "${e.message} (${e.javaClass.simpleName})"
    else e.message ?: e.javaClass.simpleName

private const val SHOWN_CALLS = 15
private const val REPORT = "Please report it: https://github.com/propelmc/propel-dev/issues"
