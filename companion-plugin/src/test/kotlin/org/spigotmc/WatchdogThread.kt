package org.spigotmc

/** As much of the server's as anybody else may use. */
object WatchdogThread {
  @JvmField @Volatile var hasStarted = false

  /** Whether it looked at each tick. */
  val ticks = mutableListOf<Boolean>()

  @JvmStatic
  fun tick() {
    ticks += hasStarted
  }
}
