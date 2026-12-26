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

  /**
   * The last that a server said which did not start or did not live. Where Propel does not say
   * which lines are the server's, those of its VM are among them.
   */
  val serverLog: List<String>
    get() = lines("server_log").ifEmpty { lines("log_tail") }

  /** Whether the server had too little memory. The message says so, and what to set. */
  val isOutOfMemory: Boolean
    get() = word("lacked_memory") == "true"

  /**
   * Whether what a server was to be restored from is no use any more, or not there: it expired, was
   * removed, or is from before an update. Propel makes another one of the same recipe.
   */
  val isSnapshotUnusable: Boolean
    get() = code in setOf(NOT_FOUND, SNAPSHOT_STALE, UNSUPPORTED_SNAPSHOT)

  /** Whether the host has no room left, which it has again once another server is gone. */
  val isCapacityExhausted: Boolean
    get() = code == CAPACITY_EXHAUSTED

  /**
   * Whether `connect` may set it right: the token was refused (a runtime set up again has another),
   * or the daemon is going down (an upgrade, a stop), and `connect` starts it again.
   */
  val callsForConnect: Boolean
    get() = code == UNAUTHORIZED || code == DAEMON_UNREACHABLE

  /** Whether servers are what there is no room for, not memory: more memory gives none. */
  val isOutOfSlots: Boolean
    get() = word("unit") in setOf("slots", "instances")

  /** Whether disk space is what there is too little of, for a server's memory, not RAM. */
  val isOutOfDisk: Boolean
    get() = word("resource")?.startsWith(DUMP_SPACE) == true

  /** [isOutOfDisk], of a Linux system's: on a Mac that is the VM of a runtime before 0.4. */
  val isOutOfVmDisk: Boolean
    get() = word("resource")?.startsWith("$DUMP_SPACE/var/lib/propel") == true

  /** Whether there is no such thing, or not any more. */
  val isNotFound: Boolean
    get() = code == NOT_FOUND

  /**
   * Whether it is about what was asked for, so that it says nothing about any other call: a plugin
   * that Propel cannot find, or one that it could not download.
   */
  val isAboutPlugins: Boolean
    get() = code in setOf(NOT_FOUND, INVALID_ARGUMENT, RECIPE_INVALID, DOWNLOAD_FAILED)

  /** What the server logged while `expect_not_matched` was waited for. */
  val output: List<String>
    get() = lines("lines")

  private fun word(name: String): String? =
      details?.get(name)?.takeIf { it.isJsonPrimitive }?.asString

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
    const val TIMEOUT = "timeout"

    /** A console line was run, and what was expected of it never came. */
    const val EXPECT_NOT_MATCHED = "expect_not_matched"
    const val GUEST_CRASHED = "guest_crashed"
    const val INVALID_ARGUMENT = "invalid_argument"
    const val KVM_ENTRY_FAILED = "infra_kvm_entry_failed"
    const val BOOT_FAILED = "boot_failed"

    /** The snapshot was taken on a host that differs from this one, or by another Propel. */
    private const val SNAPSHOT_STALE = "snapshot_stale"
    private const val UNSUPPORTED_SNAPSHOT = "unsupported_snapshot"

    /** What `details.resource` begins with when a disk is short; its directory follows. */
    private const val DUMP_SPACE = "space for a memory dump in "

    const val RECIPE_INVALID = "recipe_invalid"
    const val DOWNLOAD_FAILED = "download_failed"

    /** For an error answer that isn't in Propel's shape. */
    const val UNKNOWN = "unknown"
  }
}

/** No Propel daemon answers: nothing listens, what does isn't Propel, or it went quiet. */
internal class PropelUnreachableException(
    message: String,
    cause: Throwable? = null,
    /** False when there is no runtime on this machine that could. */
    val isInstalled: Boolean = true,
) : PropelException(message, cause)

/** Propel answered, but with something this build of propel-dev can't read. */
internal class PropelProtocolException(message: String, cause: Throwable? = null) :
    PropelException(message, cause)

/** The runtime lacks [missing], which Propel Dev cannot do without ([Features.REQUIRED]). */
internal class PropelTooOldException(val missing: List<String>) : PropelException(MESSAGE) {
  companion object {
    const val MESSAGE = "This Propel runtime is too old for Propel Dev"
  }
}
