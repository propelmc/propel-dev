package dev.propelmc.cli.propel

import com.google.gson.JsonObject
import java.io.IOException

/** A call to Propel's API that came to nothing. Every message is meant for the user. */
internal sealed class PropelException(message: String, cause: Throwable? = null) :
    IOException(message, cause)

/**
 * Propel answered with an error. [code] is one of its stable error codes (`not_found`, `in_use`,
 * `recipe_invalid`…) and the only part to decide anything by. [status] is null for an error that
 * ended a stream, which had begun with a 200.
 */
internal class PropelApiException(
    val status: Int?,
    val code: String,
    message: String,
    val retryable: Boolean = false,
    val details: JsonObject? = null,
) : PropelException(message) {

  /** `recipe_invalid` lists each problem; other errors have none. */
  val problems: List<String>
    get() = lines("problems")

  /** The last that a server said which did not start or did not live. */
  val logTail: List<String>
    get() = lines("log_tail")

  /**
   * Whether what a server was to be restored from is no use any more, or not there: it expired, was
   * removed, or is from before an update. Propel makes another one of the same recipe.
   */
  val isSnapshotUnusable: Boolean
    get() = code in setOf(NOT_FOUND, SNAPSHOT_STALE, UNSUPPORTED_SNAPSHOT)

  private fun lines(name: String): List<String> =
      details
          ?.get(name)
          ?.takeIf { it.isJsonArray }
          ?.asJsonArray
          ?.filter { it.isJsonPrimitive }
          ?.map { it.asString }
          .orEmpty()

  companion object {
    const val UNAUTHORIZED = "unauthorized"
    const val NOT_FOUND = "not_found"

    /** The host has no room left, which it has again once another server is gone. */
    const val CAPACITY_EXHAUSTED = "capacity_exhausted"

    /** The snapshot was taken on a host that differs from this one, or by another Propel. */
    private const val SNAPSHOT_STALE = "snapshot_stale"
    private const val UNSUPPORTED_SNAPSHOT = "unsupported_snapshot"

    /** For an error answer that isn't in Propel's shape. */
    const val UNKNOWN = "unknown"
  }
}

/** No Propel daemon answers: nothing listens, what does isn't Propel, or it went quiet. */
internal class PropelUnreachableException(message: String, cause: Throwable? = null) :
    PropelException(message, cause)

/** Propel answered, but with something this build of propel-dev can't read. */
internal class PropelProtocolException(message: String, cause: Throwable? = null) :
    PropelException(message, cause)
