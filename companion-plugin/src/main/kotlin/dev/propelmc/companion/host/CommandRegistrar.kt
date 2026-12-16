package dev.propelmc.companion.host

import java.lang.reflect.Constructor
import java.util.logging.Logger
import org.bukkit.Server
import org.bukkit.command.PluginCommand
import org.bukkit.command.SimpleCommandMap
import org.bukkit.help.GenericCommandHelpTopic
import org.bukkit.plugin.Plugin
import org.bukkit.plugin.PluginDescriptionFile
import org.bukkit.plugin.java.JavaPlugin

/**
 * Registers a plugin's `commands:` through the public `CommandMap` API.
 *
 * `PluginCommand`'s constructor is package-private to `org.bukkit.command`, and Paper's
 * `PluginClassLoader` refuses to load `org.bukkit.*` classes from a plugin jar, so a helper class
 * in that package is not an option (see [dev.propelmc.companion.ProtectedPackagesTest]). The
 * standard escape hatch every Bukkit plugin framework uses is a cached reflective constructor.
 *
 * Paper fills `/help` once, before the companion can load anything, so each command's topic is
 * added here as well.
 */
class CommandRegistrar(private val server: Server, private val logger: Logger) {

  private companion object {
    val pluginCommandCtor: Constructor<PluginCommand> =
        PluginCommand::class
            .java
            .getDeclaredConstructor(String::class.java, Plugin::class.java)
            .apply { isAccessible = true }
  }

  fun register(plugin: JavaPlugin, description: PluginDescriptionFile) {
    for ((rawName, spec) in description.commands) {
      val name = rawName.lowercase()
      val command = pluginCommandCtor.newInstance(name, plugin)
      configure(command, spec as Map<*, *>?)
      if (!server.commandMap.register(description.name, command)) {
        logger.warning(
            "Another plugin already has the command '$name'; " +
                "use '/${description.name.lowercase()}:$name'"
        )
      }
      server.helpMap.addTopic(GenericCommandHelpTopic(command))
    }
    // Those in `commands.yml` that lead to a command which came late: Paper has dropped them.
    (server.commandMap as? SimpleCommandMap)?.registerServerAliases()
    BrigadierSync.sync(server)
  }

  private fun configure(command: PluginCommand, spec: Map<*, *>?) {
    if (spec == null) return // `name:` with no body is a valid command
    spec["description"]?.let { command.description = it.toString() }
    spec["usage"]?.let { command.usage = it.toString() }
    spec["permission"]?.let { command.permission = it.toString() }
    when (val aliases = spec["aliases"]) {
      null -> {}
      is List<*> -> command.aliases = aliases.map { it.toString() }
      else -> command.aliases = listOf(aliases.toString())
    }
  }
}
