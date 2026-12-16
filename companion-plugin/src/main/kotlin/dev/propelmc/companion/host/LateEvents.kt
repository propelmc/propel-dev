package dev.propelmc.companion.host

import com.destroystokyo.paper.event.server.ServerExceptionEvent
import com.destroystokyo.paper.exception.ServerEventException
import java.util.logging.Level
import java.util.logging.Logger
import org.bukkit.event.Event
import org.bukkit.event.EventException
import org.bukkit.plugin.PluginManager
import org.bukkit.plugin.RegisteredListener

/**
 * Has [listeners] hear of [event], which the server fired before they were there. As with any
 * event, what one of them throws is reported and keeps it from none of the others.
 */
internal fun tellLate(
    event: Event,
    listeners: Collection<RegisteredListener>,
    manager: PluginManager,
    logger: Logger,
) {
  for (listener in listeners) {
    if (!listener.plugin.isEnabled) continue
    try {
      listener.callEvent(event)
    } catch (
        @Suppress("TooGenericExceptionCaught") // Paper hands on whatever the handler threw.
        e: Throwable) {
      val cause = (e as? EventException)?.cause ?: e
      val problem = "Could not pass ${event.eventName} to ${listener.plugin.name}"
      logger.log(Level.SEVERE, problem, cause)
      val shown = ServerEventException(problem, cause, listener.plugin, listener.listener, event)
      manager.callEvent(ServerExceptionEvent(shown))
    }
  }
}
