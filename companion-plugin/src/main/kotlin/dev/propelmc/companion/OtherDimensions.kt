package dev.propelmc.companion

import dev.propelmc.companion.sync.SyncPaths
import java.io.File
import java.io.IOException
import org.bukkit.Server
import org.bukkit.World
import org.bukkit.WorldCreator
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.world.ChunkLoadEvent

/**
 * The nether and the end that belong to the default world. Every portal leads to these two, from
 * the dev world as well, so what is built there is part of the project's state.
 *
 * The server has them from its start, but unlike the default world it lets go of them, and gives
 * the ones loaded under their names the same place again. So they can be replaced in a running
 * server. That is only worth the time when there is something to put there.
 *
 * Main-thread confined.
 */
class OtherDimensions(
    private val server: Server,
    /**
     * Loads a world, or answers null when the server refuses. Injectable with [unloadWorld], as
     * MockBukkit refuses nothing.
     */
    private val createWorld: (WorldCreator) -> World? = { it.createWorld() },
    private val unloadWorld: (World) -> Boolean = { server.unloadWorld(it, false) },
) : Listener {
  private val visitedRoots = sortedSetOf<String>()

  /** What the server calls the world of one of [ROOTS]. */
  fun nameOf(root: String): String = server.worlds.first().name + ROOTS.getValue(root)

  /** The loaded world for one of [ROOTS], or null when the server runs without it. */
  fun find(root: String): World? = server.getWorld(nameOf(root))

  /**
   * The loaded worlds that anybody or anything has been in, in this server or in the one their
   * files are from, by their root. The region files do not tell: every new world starts with some.
   */
  fun visited(): Map<String, World> =
      visitedRoots.mapNotNull { root -> find(root)?.let { root to it } }.toMap()

  /** The chunks that come with a new world do without this event, and precede this plugin. */
  @EventHandler(priority = EventPriority.MONITOR)
  fun onChunkLoad(event: ChunkLoadEvent) {
    if (event.world.environment == World.Environment.NORMAL) return
    ROOTS.keys.firstOrNull { find(it) == event.world }?.let(visitedRoots::add)
  }

  /**
   * Loads the world of [root] again, after [swap] has changed the files in its directory. What
   * [swap] leaves out, the server generates again, with the same seed as before.
   */
  fun replace(root: String, swap: (File) -> Unit) {
    val world = checkNotNull(find(root))
    val creator = WorldCreator(world.name).environment(world.environment).seed(world.seed)
    val directory = world.worldFolder // Not known once it is unloaded.
    if (!unloadWorld(world)) throw IOException("could not unload the world '${world.name}'")
    swap(directory)
    createWorld(creator) ?: throw IOException("the server refused to load '${creator.name()}'")
    visitedRoots += root
  }

  companion object {
    /** The logical roots, and what the names of their worlds end with. */
    val ROOTS = mapOf(SyncPaths.NETHER to "_nether", SyncPaths.THE_END to "_the_end")
  }
}
