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
    /** The two that MockBukkit has no refusal for. See [WorldRefresher]. */
    private val createWorld: (WorldCreator) -> World? = { it.createWorld() },
    private val unloadWorld: (World) -> Boolean = { server.unloadWorld(it, false) },
) : Listener {
  private val visited = sortedSetOf<String>()

  /** The loaded world for one of [ROOTS], or null when the server runs without it. */
  fun find(root: String): World? =
      server.getWorld(server.worlds.first().name + ROOTS.getValue(root))

  /**
   * The loaded worlds that anybody or anything has been in, in this server or in the one their
   * files are from, by their root. The region files do not tell: every new world starts with some.
   */
  fun visited(): Map<String, World> =
      visited.mapNotNull { root -> find(root)?.let { root to it } }.toMap()

  /** The chunks that come with a new world do without this event, and precede this plugin. */
  @EventHandler(priority = EventPriority.MONITOR)
  fun onChunkLoad(event: ChunkLoadEvent) {
    if (event.world.environment == World.Environment.NORMAL) return
    ROOTS.keys.firstOrNull { find(it) == event.world }?.let(visited::add)
  }

  /** Loads the world of [root] again, after [swap] has changed the files in its directory. */
  fun replace(root: String, swap: (File) -> Unit) {
    val world = checkNotNull(find(root))
    val creator = WorldCreator(world.name).environment(world.environment)
    val directory = world.worldFolder // Not known once it is unloaded.
    if (!unloadWorld(world)) throw IOException("could not unload the world '${world.name}'")
    swap(directory)
    createWorld(creator) ?: throw IOException("the server refused to load '${creator.name()}'")
    visited += root
  }

  companion object {
    /** The logical roots, and what the names of their worlds end with. */
    val ROOTS = mapOf(SyncPaths.NETHER to "_nether", SyncPaths.THE_END to "_the_end")

    private val LEGACY_DIRECTORIES = listOf("DIM-1", "DIM1")
    private val CHUNK_DIRECTORIES = listOf("region", "entities", "poi")

    /**
     * Up to 1.21 each of the two is a world directory of its own with the chunks in `DIM-1` or
     * `DIM1`. From 26 on they are in the directory itself. Brings [directory] from the old form to
     * the new one, as far as that goes without reading the files: the chunks. Minecraft converts
     * what is in them as it loads them.
     */
    fun modernize(directory: File) {
      val legacy = LEGACY_DIRECTORIES.map { File(directory, it) }.firstOrNull { it.isDirectory }
      if (legacy == null) return
      val kept = CHUNK_DIRECTORIES.map { File(legacy, it) }.filter { it.isDirectory }
      directory.listFiles().orEmpty().filter { it != legacy }.forEach { it.deleteRecursively() }
      kept.forEach { it.renameTo(File(directory, it.name)) }
      legacy.deleteRecursively()
    }
  }
}
