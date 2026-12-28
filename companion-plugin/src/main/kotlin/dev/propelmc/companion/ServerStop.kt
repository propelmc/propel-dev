package dev.propelmc.companion

import dev.propelmc.companion.host.fieldsOf
import java.lang.reflect.Field
import java.util.logging.Level
import java.util.logging.Logger
import org.bukkit.Server
import org.bukkit.Statistic
import org.bukkit.entity.Entity
import org.bukkit.entity.Player
import org.bukkit.event.inventory.InventoryCloseEvent
import org.bukkit.plugin.Plugin

/**
 * What a server does to its plugins and players as it stops, for one that Propel is about to stop
 * from outside. Its state goes on in another server, and has to be what it had been after a stop
 * and a start: plugins save something else at a stop than at a `/reload`, a player who leaves drops
 * what is on their cursor. `compare/` holds this against an ordinary server.
 *
 * Unlike there nobody is disconnected, as Propel is yet to send the players on, and all of it can
 * be taken back, as this server goes on when no other can take its place. What a Paper does not
 * have goes without saying: the save is worth more. Main thread only.
 */
internal class ServerStop(
    private val server: Server,
    private val logger: Logger,
    private val hooks: ShutdownHooks = ShutdownHooks.ofThisJvm(),
) {
  private val stopped = mutableSetOf<Plugin>()

  /** Who was counted as having left. This server may be saved more than once. */
  private var left = emptyList<Player>()

  /**
   * Disables the plugins of these [names] in this order, so that the `onDisable` of each saves what
   * it only has in memory, and waits for their last tasks.
   */
  fun plugins(names: List<String>) = asStopping {
    val deadline = System.currentTimeMillis() + LAST_TASKS_MS
    names.forEach { stopPlugin(it, deadline) }
  }

  private fun stopPlugin(name: String, deadline: Long) {
    val plugin = server.pluginManager.getPlugin(name) ?: return
    stopped += plugin // Also one that has disabled itself: its hooks are still to run.
    if (!plugin.isEnabled) return
    server.pluginManager.disablePlugin(plugin)
    // What it saves on other threads is not stopped with it, and would be cut short.
    while (server.scheduler.activeWorkers.any { it.owner == plugin }) {
      if (System.currentTimeMillis() >= deadline) {
        logger.warning("$name still runs tasks. What they save from here on is lost")
        return
      }
      Thread.sleep(LAST_TASKS_POLL_MS)
    }
  }

  /** Ends whatever the players are in the middle of, before they and their worlds are saved. */
  fun players() {
    left = left.filter { it.isOnline }
    for (player in server.onlinePlayers) {
      try {
        endActionsOf(player)
      } catch (@Suppress("TooGenericExceptionCaught") e: Exception) { // Another plugin's listener.
        logger.log(Level.WARNING, "Could not end what ${player.name} was doing", e)
      }
    }
  }

  private fun endActionsOf(player: Player) {
    // Only who leaves drops what is in their hands. Others get it back into the inventory.
    whileTrue(handleOf(player), "disconnected") {
      player.eject()
      if (player.isSleeping) player.wakeup(false)
      // Also without an open one: that is the crafting grid of their own.
      player.closeInventory(InventoryCloseEvent.Reason.DISCONNECT)
    }
    if (left.none { it === player }) player.incrementStatistic(Statistic.LEAVE_GAME)
    left += player
  }

  /**
   * To be called once the players are saved. A vehicle is saved with the player who is alone in it,
   * and with nobody if there are more. As they leave one after the other, the last one is alone.
   * The others stay where they were saved, as some ways to save a world save its players again.
   */
  fun sharedVehicles() {
    val riders = server.onlinePlayers.filter { it.vehicle != null }.groupBy { outermostOf(it) }
    for (shared in riders.values.filter { it.size > 1 }) {
      for (player in shared.dropLast(1)) {
        val place = player.location
        // Minecraft saves a rider in the middle of the vehicle, as high as they sit.
        player.vehicle?.location?.let { place.set(it.x, place.y, it.z) }
        player.leaveVehicle()
        player.teleport(place)
      }
      shared.last().saveData()
    }
  }

  private fun outermostOf(rider: Entity): Entity = generateSequence(rider) { it.vehicle }.last()

  /**
   * Runs the shutdown hooks of the plugins that were [stopped][plugins], which some databases close
   * their files in. The JVM comes to them last, but this one never does.
   */
  fun shutdownHooks() {
    try {
      asStopping(::runHooks)
    } catch (@Suppress("TooGenericExceptionCaught") e: Exception) { // The state is worth more.
      logger.log(Level.WARNING, "Could not run the shutdown hooks of the plugins", e)
    }
  }

  private fun runHooks() {
    val ours = stopped.mapTo(mutableSetOf()) { it.javaClass.classLoader }
    val others = server.pluginManager.plugins.map { it.javaClass.classLoader }.toSet() - ours
    hooks.runExceptOf(others + server.javaClass.classLoader, HOOKS_MS)?.let {
      logger.warning("$it still runs as a shutdown hook. What it saves from here on is lost")
    }
  }

  /** Plugins ask `isStopping()` whether they are disabled for good. */
  private fun <T> asStopping(work: () -> T): T = whileTrue(handleOf(server), "hasStopped", work)

  /** Does [work] while the [flag] of [owner] is set, where it has one. */
  private fun <T> whileTrue(owner: Any?, flag: String, work: () -> T): T {
    val field = owner?.let { fieldOf(it, flag) }
    if (field == null || field.getBoolean(owner)) return work()
    field.setBoolean(owner, true)
    try {
      return work()
    } finally {
      field.setBoolean(owner, false)
    }
  }

  /** Minecraft's own object behind one of CraftBukkit's. */
  private fun handleOf(of: Any): Any? =
      try {
        of.javaClass.getMethod(if (of is Server) "getServer" else "getHandle").invoke(of)
      } catch (_: ReflectiveOperationException) {
        null
      }

  private fun fieldOf(owner: Any, name: String): Field? =
      fieldsOf(owner)
          .firstOrNull { it.name == name && it.type == Boolean::class.javaPrimitiveType }
          ?.takeIf { it.trySetAccessible() }

  private companion object {
    /** Less than the CLI waits for the whole answer. The server stands still meanwhile. */
    const val LAST_TASKS_MS = 5_000L
    const val LAST_TASKS_POLL_MS = 20L
    const val HOOKS_MS = 5_000L
  }
}
