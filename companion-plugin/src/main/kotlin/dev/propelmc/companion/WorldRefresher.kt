package dev.propelmc.companion

import com.google.gson.annotations.SerializedName
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.logging.Level
import org.bukkit.Location
import org.bukkit.World
import org.bukkit.WorldCreator
import org.bukkit.WorldType
import org.bukkit.plugin.java.JavaPlugin

/**
 * The companion's secondary-world primitives for the void-only world-refresh pattern: the server's
 * default world is a tiny void world that never changes; the actual dev world is a secondary world
 * the CLI syncs into the world container and asks this class to (re)load.
 *
 * [refresh] is one half of the fresh-server swap sequence — the CLI syncs world files, requests the
 * refresh, and only then host-loads the plugin (world refresh strictly precedes host-load, so
 * `onEnable` can never capture a `World` the refresh is about to invalidate). [warmup] exercises
 * the world-load path once so the first real refresh in a JVM doesn't pay the ~0.4 s JIT-cold
 * penalty; when to invoke it is the caller's policy.
 *
 * Main-thread confined, like everything the message handler drives.
 */
class WorldRefresher(
    private val plugin: JavaPlugin,
    /**
     * Where world directories live — the server root. Injected rather than read from
     * `server.worldContainer` so tests can point it at a temp dir (and because MockBukkit doesn't
     * implement `getWorldContainer`). Where in it a world is depends on the server: [WorldLayout].
     */
    private val worldContainer: File,
    /**
     * Loads the world [WorldCreator] describes, or null when the server refuses. Injectable for the
     * same reason [unloadWorld] is: MockBukkit always succeeds, so the refusal branches are
     * unreachable from outside without a seam.
     */
    private val createWorld: (WorldCreator) -> World? = { it.createWorld() },
    /** Unloads a world, false when the server refuses. See [createWorld]. */
    private val unloadWorld: (World, Boolean) -> Boolean = { world, save ->
      plugin.server.unloadWorld(world, save)
    },
) {
  private val layout: WorldLayout
    get() = WorldLayout.of(plugin.server, worldContainer)

  companion object {
    /** The throwaway world [warmup] loads and unloads. */
    const val WARMUP_WORLD_NAME = "_propel_warmup"

    // Paper's async chunk I/O can still be writing world files when unloadWorld returns, so a
    // one-shot delete can race a late write and leave the directory behind. Retry off-thread.
    private const val DELETE_RETRIES = 10
    private const val DELETE_RETRY_DELAY_TICKS = 10L // 0.5 s

    // Superflat preset with no layers in a void biome: loading it exercises the full chunk
    // pipeline (the JIT warmup that matters) while generating essentially nothing.
    private const val VOID_GENERATOR_SETTINGS = """{"layers": [], "biome": "minecraft:the_void"}"""
  }

  sealed class Outcome {
    abstract val worldName: String
    abstract val durationMs: Long

    /**
     * [reloaded] is true when a previous incarnation was found loaded and unloaded before this load
     * — the difference between a first load and a genuine replacement. It is the only proof of that
     * available across the socket: the world's UUID deliberately survives a refresh (see
     * [resolveUidCollision]), so it cannot distinguish the two.
     */
    data class Ok(
        override val worldName: String,
        override val durationMs: Long,
        val reloaded: Boolean,
    ) : Outcome()

    data class Failed(
        override val worldName: String,
        val message: String,
        override val durationMs: Long,
    ) : Outcome()
  }

  /**
   * Loads (or reloads) the secondary world [worldName] from its already-synced directory. A
   * previous incarnation is unloaded first with `save = false` — the synced files are the
   * authoritative state, and letting the stale incarnation save would overwrite them with exactly
   * the world state the refresh exists to replace.
   *
   * A world without files is generated as [generation] says, or refused when that is null.
   */
  fun refresh(worldName: String, generation: Map<String, String>? = null): Outcome {
    val start = System.currentTimeMillis()
    fun failed(message: String) =
        Outcome.Failed(worldName, message, System.currentTimeMillis() - start)

    val defaultWorld = plugin.server.worlds.firstOrNull()
    refreshGuardFailure(worldName, defaultWorld?.name, generation != null)?.let {
      return failed(it)
    }
    val creator =
        try {
          WorldGeneration.creator(worldName, generation.orEmpty())
        } catch (e: IllegalArgumentException) {
          return failed(e.message.orEmpty())
        }

    val previous = plugin.server.getWorld(worldName)
    if (previous != null && !unload(previous, parkAt = defaultWorld?.spawnLocation)) {
      return failed("could not unload the previous incarnation of '$worldName'")
    }

    val isNew = !layout.hasWorld(worldName)
    if (!isNew) takeSettings(worldName)
    resolveUidCollision(worldName)
    val world = createWorld(creator) ?: if (forgetUuid(worldName)) createWorld(creator) else null
    return if (world == null) failed("the server refused to load world '$worldName'")
    else {
      if (isNew && defaultWorld != null) takeRules(from = defaultWorld, to = world)
      makeRespawnWorld(world)
      plugin.logger.info("Refreshed world '$worldName'")
      Outcome.Ok(worldName, System.currentTimeMillis() - start, reloaded = previous != null)
    }
  }

  /**
   * Unload refuses while players stand in the world; parking them at the default spawn is the
   * mechanical minimum. Where players should actually end up is presentation-time policy that lives
   * with the transfer machinery, not here.
   */
  private fun unload(world: World, parkAt: Location?): Boolean {
    if (parkAt != null) {
      for (player in world.players) player.teleport(parkAt)
    }
    return unloadWorld(world, false)
  }

  /**
   * `server.properties` sets these for the default world only. A world of the project's own has
   * them in its files.
   */
  private fun takeRules(from: World, to: World) {
    to.difficulty = from.difficulty
    to.isHardcore = from.isHardcore
  }

  /**
   * From Minecraft 26 on, Paper has a world's spawn, difficulty and age in a file of its own. A
   * world that has never been in a Paper server lacks it, and has them in its `level.dat` alone.
   */
  private fun takeSettings(worldName: String) {
    val settings = layout.settingsOf(worldName) ?: return
    if (settings.isFile) return
    try {
      LevelDat.read(LevelDat.keptIn(worldContainer))?.writeSettingsTo(settings)
    } catch (e: IOException) {
      plugin.logger.log(Level.WARNING, "Could not read the level.dat of '$worldName'", e)
    }
  }

  /**
   * Has the server itself look for a safe place in [world] for whoever is new or has died. Servers
   * before 1.21.9 cannot: there only [DevWorldRouter] sends them to the world's spawn.
   */
  private fun makeRespawnWorld(world: World) {
    try {
      plugin.server.respawnWorld = world
    } catch (_: NoSuchMethodError) {
      // See above.
    }
  }

  /**
   * A world directory cloned from a still-loaded world carries that world's `uid.dat`, and Bukkit
   * refuses to load two worlds with the same UUID — `createWorld` returns null with only a console
   * line. Deleting the copy's `uid.dat` mints a fresh UUID for the new incarnation; done only on a
   * genuine collision (or an unreadable file) so an ordinary refresh keeps its stable world UUID.
   */
  private fun resolveUidCollision(worldName: String) {
    val uidFile = File(File(worldContainer, worldName), "uid.dat")
    if (!uidFile.isFile) return
    val uuid =
        try {
          DataInputStream(uidFile.inputStream().buffered()).use {
            UUID(it.readLong(), it.readLong())
          }
        } catch (_: IOException) {
          null // unreadable — the server would trip over it, so mint fresh below
        }
    if (uuid == null || plugin.server.getWorld(uuid) != null) uidFile.delete()
  }

  /**
   * From Minecraft 26 on a world's UUID is in a file of Paper's own format, so a collision is only
   * known once the server has refused the world. Without the file it gets a new one. Returns
   * whether there was one to remove.
   */
  private fun forgetUuid(worldName: String): Boolean = layout.uuidsOf(worldName).any(File::delete)

  /** The reason [worldName] can't be refreshed at all, or null when the request is well-formed. */
  private fun refreshGuardFailure(
      worldName: String,
      defaultWorldName: String?,
      mayGenerate: Boolean,
  ): String? =
      when {
        worldName.isBlank() -> "worldRefresh needs a worldName"
        worldName == defaultWorldName ->
            "'$worldName' is the server's default world, which Bukkit cannot unload — " +
                "the dev world must load under a different name than the server's level-name"
        !mayGenerate && !layout.hasWorld(worldName) ->
            "no world files for '$worldName' in ${worldContainer.absolutePath} — " +
                "world sync must complete before the refresh"
        else -> null
      }

  /**
   * Generates a throwaway void world, saves it and loads it again, then deletes its directory. What
   * the first refresh of a JVM would have to load and compile is then in the snapshot: on Paper
   * 26.3 a pushed world took 70 ms to load instead of 190.
   */
  fun warmup(): Outcome {
    val start = System.currentTimeMillis()
    // A leftover from a crashed run must not be loaded as a stale world.
    deleteWarmupWorld()
    val problem = warmupRound(save = true) ?: warmupRound(save = false)
    if (problem != null) deleteWarmupWorld()
    val took = System.currentTimeMillis() - start
    return if (problem != null) Outcome.Failed(WARMUP_WORLD_NAME, problem, took)
    else Outcome.Ok(WARMUP_WORLD_NAME, took, reloaded = false)
  }

  private fun deleteWarmupWorld() =
      layout.candidates(WARMUP_WORLD_NAME).forEach { it.deleteRecursively() }

  /** Loads the warmup world with one chunk and unloads it. Without [save] its files go as well. */
  private fun warmupRound(save: Boolean): String? {
    val creator =
        WorldCreator(WARMUP_WORLD_NAME)
            .type(WorldType.FLAT)
            .generatorSettings(VOID_GENERATOR_SETTINGS)
            .generateStructures(false)
    val world = createWorld(creator) ?: return "the server refused to load the warmup world"
    // Newer servers keep no chunks around a spawn, and so would load none.
    world.getChunkAt(0, 0)
    val dir = world.worldFolder // Where the server put it. Not known once it is unloaded.
    val unloaded = unloadWorld(world, save)
    if ((!save || !unloaded) && !dir.deleteRecursively()) retryDeleteAsync(dir, DELETE_RETRIES)
    return if (unloaded) null else "could not unload the warmup world"
  }

  /**
   * Deletion retry chain for the warmup directory: Paper's async chunk I/O may drop a late file
   * into it after unload, resurrecting the tree the synchronous delete just removed. Best-effort —
   * a directory that survives every retry is harmless (nothing references it) and is cleared by the
   * next [warmup].
   */
  private fun retryDeleteAsync(dir: File, attemptsLeft: Int) {
    if (attemptsLeft <= 0) {
      plugin.logger.fine("Warmup world directory not fully deleted: ${dir.absolutePath}")
      return
    }
    plugin.server.scheduler.runTaskLaterAsynchronously(
        plugin,
        Runnable { if (!dir.deleteRecursively()) retryDeleteAsync(dir, attemptsLeft - 1) },
        DELETE_RETRY_DELAY_TICKS,
    )
  }
}

/** Mirror of the CLI's `WorldRefreshRequest` — same JSON shape, no cross-module dependency. */
data class HostWorldRefreshRequest(
    val requestId: String = "",
    val worldName: String = "",
    /** The `server.properties` about world generation, or null when the world must have files. */
    val generation: Map<String, String>? = null,
)

/** Mirror of the CLI's `WorldWarmupRequest`. */
data class HostWorldWarmupRequest(val requestId: String = "")

/** Mirror of the CLI's `WorldOpStatus`; serialized as the lowercase wire values. */
enum class HostWorldOpStatus {
  @SerializedName("ok") OK,
  @SerializedName("failed") FAILED,
}

/** Which world primitive a `worldReport` answers. Mirror of the CLI's `WorldOp`. */
enum class HostWorldOp {
  @SerializedName("refresh") REFRESH,
  @SerializedName("warmup") WARMUP,
}

/**
 * Mirror of the CLI's `WorldReport`, sent as a `worldReport` message. Answers both world
 * primitives, discriminated by [op]; [requestId] echoes the request so the CLI's waiter can discard
 * stale answers. [durationMs] is the companion-side cost of the world operation (the CLI times its
 * own wall clock separately, like the load path). [reloaded] is true when the refresh unloaded a
 * previous incarnation before loading — the CLI's only handle on whether a repeat refresh really
 * replaced the world rather than silently no-op'ing.
 */
data class HostWorldReport(
    val requestId: String,
    val status: HostWorldOpStatus,
    val op: HostWorldOp,
    val worldName: String,
    val durationMs: Long,
    val reloaded: Boolean = false,
    val message: String? = null,
)
