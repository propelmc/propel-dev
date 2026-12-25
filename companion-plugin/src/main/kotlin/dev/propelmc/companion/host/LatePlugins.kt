@file:Suppress("DEPRECATION") // Bukkit deprecates plugin.yml's own types, which older Papers have

package dev.propelmc.companion.host

import java.io.File
import java.nio.file.Files
import java.util.logging.Level
import java.util.logging.Logger
import org.bukkit.Server
import org.bukkit.event.Event
import org.bukkit.event.server.ServerLoadEvent
import org.bukkit.event.world.WorldInitEvent
import org.bukkit.event.world.WorldLoadEvent
import org.bukkit.help.GenericCommandHelpTopic
import org.bukkit.plugin.Plugin

/**
 * Brings plugins into a server that has started, by what Paper does with those it finds as it
 * starts. Main thread only.
 */
internal class LatePlugins(private val server: Server, private val logger: Logger) {

  /**
   * Loads the plugins in [jars], which are in the server's `plugins`: Paper constructs all of them,
   * each after those it depends on, and only then calls each one's `onLoad`. One at a time, a
   * plugin would find those that it hands itself to in its constructor past their `onLoad`, where
   * they expect nobody any more. Returns those that were loaded. Why another was not is in the log.
   */
  fun load(jars: List<File>): List<Plugin> {
    if (jars.isEmpty()) return emptyList()
    // Bukkit's own has the method too, and finds nobody there who would load a plugin.
    val manager = ReflectionProbe.paperManagerOf(server) ?: server.pluginManager
    return try {
          manager.loadPlugins(jars.toTypedArray())
        } catch (_: NoSuchMethodError) {
          manager.loadPlugins(directoryOf(jars)) // Paper before 1.20.5.
        }
        .toList()
  }

  /** A directory with [jars] alone, outside of `plugins`. It stays: a plugin may read its jar. */
  private fun directoryOf(jars: List<File>): File {
    val directory = Files.createTempDirectory("propel-dev-plugins")
    for (jar in jars) Files.createSymbolicLink(
        directory.resolve(jar.name),
        jar.absoluteFile.toPath(),
    )
    return directory.toFile()
  }

  /**
   * Calls the `onLoad` of [plugin], which Paper has not constructed. What it throws is in the log
   * and keeps it from nothing, as with any other.
   */
  fun callOnLoad(plugin: Plugin) {
    try {
      plugin.onLoad()
    } catch (@Suppress("TooGenericExceptionCaught") e: Throwable) { // As Paper.
      logger.log(Level.SEVERE, "Error initializing plugin '${plugin.name}'", e)
    }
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
