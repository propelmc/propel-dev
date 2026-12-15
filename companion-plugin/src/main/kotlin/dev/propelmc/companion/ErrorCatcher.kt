package dev.propelmc.companion

import com.destroystokyo.paper.event.server.ServerExceptionEvent
import java.util.concurrent.ConcurrentHashMap
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.NamedTextColor
import net.kyori.adventure.text.format.TextDecoration
import org.bukkit.event.EventHandler
import org.bukkit.event.Listener
import org.bukkit.plugin.java.JavaPlugin

/**
 * Shows exceptions thrown by plugin code (event handlers, commands, scheduled tasks, `onEnable`) to
 * every op in chat, so a developer testing in game does not have to watch the terminal.
 *
 * The same exception from the same place is shown at most once per [REPEAT_INTERVAL_MS]: a task
 * that fails on every tick would otherwise flood the chat.
 */
class ErrorCatcher(
    private val plugin: JavaPlugin,
    private val clock: () -> Long = System::currentTimeMillis,
) : Listener {
  internal companion object {
    const val MAX_STACK_FRAMES = 5
    const val REPEAT_INTERVAL_MS = 10_000L
    const val MAX_REMEMBERED = 256
    const val COMPANION_PACKAGE = "dev.propelmc.companion"
  }

  // Async event handlers and tasks report from their own threads.
  private val lastShown = ConcurrentHashMap<String, Long>()

  @EventHandler
  fun onServerException(event: ServerExceptionEvent) {
    // Paper wraps what the plugin threw in a ServerException of its own.
    val thrown = event.exception.cause ?: event.exception
    if (shouldShow(thrown)) broadcastError(thrown)
  }

  private fun shouldShow(thrown: Throwable): Boolean {
    val now = clock()
    if (lastShown.size >= MAX_REMEMBERED) lastShown.clear()
    var show = false
    lastShown.compute("${thrown.javaClass.name}@${thrown.stackTrace.firstOrNull()}") { _, last ->
      show = last == null || now - last >= REPEAT_INTERVAL_MS
      if (show) now else last
    }
    return show
  }

  internal fun broadcastError(throwable: Throwable) {
    val frames = throwable.stackTrace.filterNot { it.className.startsWith(COMPANION_PACKAGE) }
    val lines = buildList {
      add(Component.empty())
      add(
          Component.text("  Exception: ", NamedTextColor.RED, TextDecoration.BOLD)
              .append(Component.text(throwable.javaClass.simpleName, NamedTextColor.WHITE))
      )
      add(Component.text("  ${throwable.message ?: "no message"}", NamedTextColor.RED))
      for (frame in frames.take(MAX_STACK_FRAMES)) add(frameLine(frame))
      val hidden = frames.size - MAX_STACK_FRAMES
      if (hidden > 0) add(Component.text("    ... $hidden more", NamedTextColor.DARK_GRAY))
      add(Component.empty())
    }
    for (player in plugin.server.onlinePlayers) {
      if (player.isOp) lines.forEach(player::sendMessage)
    }
  }

  private fun frameLine(frame: StackTraceElement): Component {
    val method = "${frame.className.substringAfterLast('.')}.${frame.methodName}"
    val location = frame.fileName?.let { "$it:${frame.lineNumber}" } ?: "unknown source"
    return Component.text("    at ", NamedTextColor.DARK_GRAY)
        .append(Component.text(method, NamedTextColor.GRAY))
        .append(Component.text(" ($location)", NamedTextColor.WHITE))
  }
}
