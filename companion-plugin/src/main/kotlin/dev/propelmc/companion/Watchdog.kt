package dev.propelmc.companion

import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.Timer
import kotlin.concurrent.schedule

/**
 * Paper's watchdog, which takes a main thread that is busy for ten seconds for one that hangs, and
 * fills the log with what it does. It leaves a server alone that is still starting. Plugins and a
 * world that come later take as long, so it is told the same of them.
 *
 * After [limitMs] it is itself again. So of a plugin that hangs, the log says where, and that
 * before the CLI's `SessionLimits.deployMs` is over and the session says who did not load.
 */
internal class Watchdog(serverClasses: ClassLoader?, private val limitMs: Long = LIMIT_MS) {
  /** What Paper itself uses as it starts, or null where there is nobody to tell. */
  private class Handle(val hasStarted: Field, val tick: Method)

  private val papers =
      try {
        val type = Class.forName("org.spigotmc.WatchdogThread", false, serverClasses)
        Handle(type.getField("hasStarted"), type.getMethod("tick"))
      } catch (_: ReflectiveOperationException) {
        null
      }

  /** Does [work] on the main thread, while the watchdog looks away. */
  fun lookAwayFor(work: () -> Unit) {
    if (papers?.hasStarted?.getBoolean(null) != true) return work()
    val back = Timer("propel-dev-watchdog", true)
    papers.tick.invoke(null)
    papers.hasStarted.setBoolean(null, false)
    // Without a tick: how long the server has not answered by then is part of what it says.
    back.schedule(limitMs) { papers.hasStarted.setBoolean(null, true) }
    try {
      work()
    } finally {
      back.cancel()
      papers.tick.invoke(null)
      papers.hasStarted.setBoolean(null, true)
    }
  }

  private companion object {
    const val LIMIT_MS = 45_000L
  }
}
