package dev.propelmc.cli.util

import java.io.IOException

/**
 * Goes on as an [InterruptedException] when an interrupt is what broke off a read or a write. Java
 * reports those as an [IOException] like any other, which would then be taken for a fault.
 */
internal fun IOException.rethrowInterrupt() {
  if (Thread.interrupted()) throw InterruptedException().initCause(this)
}
