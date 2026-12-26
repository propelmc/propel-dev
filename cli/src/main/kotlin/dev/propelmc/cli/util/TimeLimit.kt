package dev.propelmc.cli.util

import java.util.concurrent.TimeUnit

/** How long something may take from now on: [ms], or as long as it needs without. */
internal class TimeLimit(val ms: Long? = null) {
  private val began = System.nanoTime()

  /** What is left of it, down to 0. */
  val leftMs: Long
    get() {
      val took = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - began)
      return if (ms == null) Long.MAX_VALUE else (ms - took).coerceAtLeast(0)
    }

  val isOver: Boolean
    get() = leftMs == 0L
}
