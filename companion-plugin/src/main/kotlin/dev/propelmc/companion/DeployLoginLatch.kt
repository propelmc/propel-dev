package dev.propelmc.companion

import dev.propelmc.companion.host.tellLate
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import java.util.logging.Logger
import kotlin.concurrent.withLock
import net.kyori.adventure.text.Component
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.player.AsyncPlayerPreLoginEvent
import org.bukkit.plugin.PluginManager

/**
 * Holds logins back while a build is on its way into a fresh server. Propel sends the players of
 * the old server here the moment this one answers, which is before their world and the plugin are
 * there. They wait, up to [timeoutMs], and join once the CLI says that the deploy is complete.
 *
 * Every version of the metadata arms it anew or not at all: see [observe]. [refresh] reads the
 * metadata, since a login may be the first thing that happens after a restore.
 */
class DeployLoginLatch(
    private val manager: PluginManager,
    private val logger: Logger,
    private val refresh: () -> Unit = {},
    private val timeoutMs: Long = TIMEOUT_MS,
) : Listener {
  private enum class Phase {
    /** Nothing to wait for. */
    OPEN,

    /** Logins wait. */
    PENDING,

    /** The plugin did not load, so nobody gets in until the next build does. */
    FAILED,
  }

  private val lock = ReentrantLock()
  private val changed = lock.newCondition()

  // All guarded by [lock].
  private var version = 0L
  private var phase = Phase.OPEN
  private var waiting = 0

  /** How many logins are held right now. */
  val held: Int
    get() = lock.withLock { waiting }

  /**
   * Takes note of the metadata [version], and that it says a deploy is [pending]. A version that
   * was seen before says nothing new: the deploy it announced may be long complete.
   */
  fun observe(version: Long, pending: Boolean) {
    lock.withLock {
      if (version <= this.version) return
      this.version = version
      enter(if (pending) Phase.PENDING else Phase.OPEN)
    }
  }

  /** The plugin runs: everybody who waits may join. */
  fun complete() = lock.withLock { enter(Phase.OPEN) }

  /** The plugin does not run: everybody who waits is turned away. */
  fun fail() = lock.withLock { enter(Phase.FAILED) }

  private fun enter(next: Phase) {
    phase = next
    changed.signalAll()
  }

  /** Waits for the deploy. False when it failed or took too long. */
  private fun await(): Boolean = lock.withLock {
    var left = TimeUnit.MILLISECONDS.toNanos(timeoutMs)
    waiting++
    try {
      while (phase == Phase.PENDING && left > 0) left = changed.awaitNanos(left)
    } finally {
      waiting--
    }
    phase == Phase.OPEN
  }

  /**
   * Whether [player] may join, once that is known. Any thread but the server's own and those of its
   * network: it asks for the metadata, and waits.
   */
  fun letsIn(player: String): Boolean {
    // Propel joins once while it builds the snapshot. No CLI is there to let it in.
    if (player == WARMUP_PLAYER) return true
    refresh()
    return await()
  }

  /** First of all listeners, so that the others see a login only once it goes on. */
  @EventHandler(priority = EventPriority.LOWEST)
  fun onPreLogin(event: AsyncPlayerPreLoginEvent) {
    val known = event.handlers.registeredListeners.toSet()
    if (letsIn(event.name)) {
      // Bukkit took the list of listeners before it called the first. The plugins that came while
      // this login was held are not on it, and some load a player's data here.
      tellLate(event, event.handlers.registeredListeners.filter { it !in known }, manager, logger)
    } else {
      event.disallow(AsyncPlayerPreLoginEvent.Result.KICK_OTHER, Component.text(FAILED_MESSAGE))
    }
  }

  companion object {
    /** The plugins that wait start in this time, too. Minecraft gives a login up after 30 s. */
    const val TIMEOUT_MS = 25_000L

    /** The name Propel's warmup join logs in with. */
    const val WARMUP_PLAYER = "PropelWarmup"

    const val FAILED_MESSAGE = "Propel Dev: plugin failed to load — check terminal"
  }
}
