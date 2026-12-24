package dev.propelmc.companion

import kotlin.concurrent.thread
import org.bukkit.Material
import org.bukkit.event.EventHandler
import org.bukkit.event.Listener
import org.bukkit.event.player.PlayerQuitEvent

/**
 * The server's support for the materials from before 1.13. It sets that up as the first plugin asks
 * for one of them: seconds, in the middle of a reload, and again after each. Set up before the base
 * snapshot, it is in every server from there.
 *
 * All of it is one class's initializer, which changes nothing that another thread minds, so one of
 * its own runs it while Propel's warmup player joins. A plugin that wants it meanwhile waits for
 * the rest.
 */
class LegacyMaterials(private val timeoutMs: Long = TIMEOUT_MS) : Listener {

  private var setup: Thread? = null

  fun prepare() {
    setup =
        thread(name = "PropelDev legacy materials", isDaemon = true) {
          Material.getMaterial("STONE", true)
        }
  }

  /**
   * Propel takes the snapshot after its player has left, so that leaves when this is done. What
   * isn't by then goes on in each server, as it may where the recipe has nobody join.
   */
  @EventHandler
  fun onQuit(event: PlayerQuitEvent) {
    if (event.player.name == DeployLoginLatch.WARMUP_PLAYER) setup?.join(timeoutMs)
  }

  private companion object {
    /** Propel waits 10 s for the player to have left. */
    const val TIMEOUT_MS = 8_000L
  }
}
