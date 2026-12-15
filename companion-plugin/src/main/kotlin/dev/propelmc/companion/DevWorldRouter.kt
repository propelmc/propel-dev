package dev.propelmc.companion

import io.papermc.paper.event.player.AsyncPlayerSpawnLocationEvent
import org.bukkit.Location
import org.bukkit.Server
import org.bukkit.World
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.entity.EntityPortalEvent
import org.bukkit.event.player.PlayerPortalEvent
import org.bukkit.event.player.PlayerRespawnEvent

/**
 * Keeps players in the dev world. The server's default world is an empty one, but it is where the
 * server sends whoever has no place of their own: somebody who joins for the first time, somebody
 * who died without a bed, and whoever comes back from the Nether or the End.
 *
 * [devWorld] answers with the name of the dev world. It is null in native mode and while the
 * snapshot is built, when the default world is the right one.
 */
class DevWorldRouter(
    private val server: Server,
    private val isPresent: (className: String) -> Boolean = ::isPresent,
    private val devWorld: () -> String?,
) {

  /** The listeners to register. Which event says where a player spawns depends on the server. */
  fun listeners(): List<Listener> =
      listOf(WayBackListener(this)) +
          if (isPresent(SPAWN_EVENT)) DevWorldSpawnListener(this)
          else LegacyDevWorldSpawnListener(this)

  /**
   * The dev world's spawn when [location] is in the default world. Null when it is in any other, as
   * it is for a player who comes back to where they were.
   */
  fun spawnInstead(location: Location): Location? = worldInstead(location)?.let(::spawnOf)

  /**
   * Where a portal leads that leads from [from] to [to], when [to] is in the default world. Out of
   * the End it is the spawn, and out of the Nether the same place.
   */
  fun portalInstead(from: Location, to: Location): Location? =
      if (from.world?.environment == World.Environment.THE_END) spawnInstead(to)
      else placeInstead(to)

  /** The same place in the dev world when [location] is in the default world, otherwise null. */
  private fun placeInstead(location: Location): Location? =
      worldInstead(location)?.let { world -> location.clone().apply { this.world = world } }

  private fun worldInstead(location: Location): World? {
    val default = server.worlds.first()
    if (location.world != default) return null
    return devWorld()?.let(server::getWorld)?.takeIf { it != default }
  }

  /** In the middle of the block, as the server places players itself. */
  private fun spawnOf(world: World): Location = world.spawnLocation.clone().add(HALF, 0.0, HALF)

  private companion object {
    /** Paper 1.21.9 and later. Listening to the older event there makes Paper warn about it. */
    const val SPAWN_EVENT = "io.papermc.paper.event.player.AsyncPlayerSpawnLocationEvent"
    const val HALF = 0.5

    fun isPresent(className: String): Boolean =
        try {
          Class.forName(className, false, DevWorldRouter::class.java.classLoader)
          true
        } catch (_: ClassNotFoundException) {
          false
        }
  }
}

/** Where a player appears who joins. Runs before they are in any world, off the main thread. */
internal class DevWorldSpawnListener(private val router: DevWorldRouter) : Listener {
  // Before any other, so that the plugin under development is asked about the dev world.
  @EventHandler(priority = EventPriority.LOWEST)
  fun onSpawn(event: AsyncPlayerSpawnLocationEvent) {
    router.spawnInstead(event.spawnLocation)?.let { event.spawnLocation = it }
  }
}

/** [DevWorldSpawnListener] for servers before 1.21.9. */
@Suppress("DEPRECATION", "removal") // Its replacement is not there.
internal class LegacyDevWorldSpawnListener(private val router: DevWorldRouter) : Listener {
  @EventHandler(priority = EventPriority.LOWEST)
  fun onSpawn(event: org.spigotmc.event.player.PlayerSpawnLocationEvent) {
    router.spawnInstead(event.spawnLocation)?.let { event.spawnLocation = it }
  }
}

/** The ways back into the overworld that end in the default world: death and portals. */
internal class WayBackListener(private val router: DevWorldRouter) : Listener {
  @EventHandler(priority = EventPriority.LOWEST)
  fun onRespawn(event: PlayerRespawnEvent) {
    router.spawnInstead(event.respawnLocation)?.let { event.respawnLocation = it }
  }

  @EventHandler(priority = EventPriority.LOWEST)
  fun onPortal(event: PlayerPortalEvent) {
    router.portalInstead(event.from, event.to)?.let { event.setTo(it) }
  }

  @EventHandler(priority = EventPriority.LOWEST)
  fun onPortal(event: EntityPortalEvent) {
    event.to?.let { router.portalInstead(event.from, it) }?.let { event.setTo(it) }
  }
}
