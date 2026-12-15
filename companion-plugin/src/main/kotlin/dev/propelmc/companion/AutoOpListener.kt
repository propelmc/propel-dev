package dev.propelmc.companion

import org.bukkit.event.EventHandler
import org.bukkit.event.Listener
import org.bukkit.event.player.PlayerJoinEvent

/**
 * Makes everybody an operator who joins for the first time, so that nobody has to type `/op` on
 * their own dev server.
 *
 * Only then: somebody who has played here and is no operator was made one and has lost it since.
 * Both the operators and the players' data go from server to server, so that stays as it is.
 */
class AutoOpListener : Listener {

  @EventHandler
  fun onPlayerJoin(event: PlayerJoinEvent) {
    val player = event.player
    // Propel's warmup join happens once, inside the snapshot, and would be an operator in every
    // server restored from it.
    if (player.hasPlayedBefore() || player.name == DeployLoginLatch.WARMUP_PLAYER) return
    player.isOp = true
  }
}
