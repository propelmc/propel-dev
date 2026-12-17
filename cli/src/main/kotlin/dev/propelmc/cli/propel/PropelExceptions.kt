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

  /** Whether the host has no room left, which it has again once another server is gone. */
  val isCapacityExhausted: Boolean
    get() = code == CAPACITY_EXHAUSTED

  /** Whether there is no such thing, or not any more. */
  val isNotFound: Boolean
    get() = code == NOT_FOUND

  /**
   * Whether it is about what was asked for, so that it says nothing about any other call: a plugin
   * that Propel cannot find, or one that it could not download.
   */
  val isAboutPlugins: Boolean
    get() = code in setOf(NOT_FOUND, INVALID_ARGUMENT, RECIPE_INVALID, DOWNLOAD_FAILED)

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
    const val CAPACITY_EXHAUSTED = "capacity_exhausted"
    const val DAEMON_UNREACHABLE = "daemon_unreachable"
    const val VERSION_MISMATCH = "version_mismatch"
    const val ENV_UNSUPPORTED = "env_unsupported"
    const val NOT_IMPLEMENTED = "not_implemented"
    const val IN_USE = "in_use"
    const val KVM_ENTRY_FAILED = "infra_kvm_entry_failed"

    /** The snapshot was taken on a host that differs from this one, or by another Propel. */
    private const val SNAPSHOT_STALE = "snapshot_stale"
    private const val UNSUPPORTED_SNAPSHOT = "unsupported_snapshot"

    private const val INVALID_ARGUMENT = "invalid_argument"
    private const val RECIPE_INVALID = "recipe_invalid"
    private const val DOWNLOAD_FAILED = "download_failed"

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

/**
 * The runtime lacks [missing], which Propel Dev cannot do without ([Features.REQUIRED]), or speaks
 * another version of the API.
 */
internal class PropelTooOldException(val missing: List<String>) : PropelException(MESSAGE) {
  companion object {
    const val MESSAGE = "Your Propel runtime is too old for this version of Propel Dev"
  }
}
