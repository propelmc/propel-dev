package dev.propelmc.cli.util

import kotlin.jvm.optionals.getOrNull
import kotlin.math.abs

/** Which process an id is of. The system gives one out again, and each container has its own. */
internal object ProcessIds {
  /** Two programs do not have it to the same second, as some systems only keep when they booted. */
  private const val TOLERANCE_MS = 2_000L

  /** When [process] began, in milliseconds since 1970, or null where the system does not tell. */
  fun beganAt(process: ProcessHandle): Long? =
      process.info().startInstant().getOrNull()?.toEpochMilli()

  /** Whether the process [pid] that began at [since] runs on this system. */
  fun isHere(pid: Long?, since: Long?): Boolean {
    if (pid == null || since == null) return false
    val began = ProcessHandle.of(pid).getOrNull()?.let(::beganAt) ?: return false
    return abs(began - since) <= TOLERANCE_MS
  }
}
