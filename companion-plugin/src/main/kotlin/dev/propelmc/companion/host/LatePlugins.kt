@file:Suppress("DEPRECATION") // Bukkit deprecates plugin.yml's own types, which older Papers have

package dev.propelmc.companion.host

import java.io.File
import java.util.logging.Logger
import org.bukkit.Server
import org.bukkit.event.Event
import org.bukkit.event.server.ServerLoadEvent
import org.bukkit.event.world.WorldInitEvent
import org.bukkit.event.world.WorldLoadEvent
import org.bukkit.help.GenericCommandHelpTopic
import org.bukkit.plugin.InvalidDescriptionException
import org.bukkit.plugin.InvalidPluginException
import org.bukkit.plugin.Plugin
import org.bukkit.plugin.UnknownDependencyException

/**
 * Brings plugins into a server that has started, by what Paper does with those it finds as it
 * starts. Main thread only.
 */
internal class LatePlugins(private val server: Server, private val logger: Logger) {

  /**
   * Loads the plugin in [jar], which is in the server's `plugins`, and calls its `onLoad`. Throws a
   * [LateLoadException] when that fails.
   */
  fun load(jar: File): Plugin {
    val problem =
        try {
          return server.pluginManager.loadPlugin(jar)
              ?: throw LateLoadException("no plugin loader takes it", null)
        } catch (e: InvalidPluginException) {
          e
        } catch (e: InvalidDescriptionException) {
          e
        } catch (e: UnknownDependencyException) {
          e
        }
    throw LateLoadException(problem.message ?: problem.javaClass.simpleName, problem)
  }

  /**
   * Enables the plugins called [names], in this order, and makes their commands known. Returns the
   * names of those that run. Why another does not is in the log.
   */
  fun enable(names: List<String>): Set<String> {
    val permissions = PermissionRegistrar(server, logger)
    // As the server has them now: a plugin may put another in its place as it is loaded.
    val loaded = names.mapNotNull(server.pluginManager::getPlugin)
    for (plugin in loaded) {
      permissions.register(plugin.description)
      server.pluginManager.enablePlugin(plugin)
    }
    if (loaded.isNotEmpty()) {
      loaded.forEach(::addHelp)
      BrigadierSync.sync(server)
    }
    return names.filter { server.pluginManager.getPlugin(it)?.isEnabled == true }.toSet()
  }

  /** Paper fills `/help` once, as it starts. */
  private fun addHelp(plugin: Plugin) {
    for (name in plugin.description.commands.keys) {
      val command = server.getPluginCommand("${plugin.name}:$name".lowercase()) ?: continue
      server.helpMap.addTopic(GenericCommandHelpTopic(command))
    }
  }

  /**
   * Tells the plugins called [names], which ask for an early start, of the worlds that are there.
   * Paper makes those after it has enabled such plugins, and only then the others.
   */
  fun announceWorlds(names: Collection<String>) {
    val worlds = server.worlds.toList()
    for (event in worlds.map(::WorldInitEvent) + worlds.map(::WorldLoadEvent)) tell(event, names)
  }

  /**
   * Tells the plugins called [names] that the server has loaded. Paper did so when it started, and
   * a plugin may leave a part of its own start to that.
   */
  fun announceServerLoad(names: Collection<String>) =
      tell(ServerLoadEvent(ServerLoadEvent.LoadType.STARTUP), names)

  private fun tell(event: Event, names: Collection<String>) {
    val listeners = event.handlers.registeredListeners.filter { it.plugin.name in names }
    tellLate(event, listeners, server.pluginManager, logger)
  }
}

/** Paper did not take a plugin. */
internal class LateLoadException(message: String, cause: Exception?) : Exception(message, cause)
