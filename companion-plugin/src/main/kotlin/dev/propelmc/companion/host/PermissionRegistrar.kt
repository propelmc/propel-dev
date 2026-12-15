package dev.propelmc.companion.host

import java.util.logging.Logger
import org.bukkit.Server
import org.bukkit.plugin.PluginDescriptionFile

/** Registers a plugin's `permissions:` through the public plugin-manager API, as Paper does. */
class PermissionRegistrar(private val server: Server, private val logger: Logger) {

  /** A permission another plugin already registered is kept, with a warning. */
  fun register(description: PluginDescriptionFile) {
    for (permission in description.permissions) {
      if (server.pluginManager.getPermission(permission.name) != null) {
        logger.warning(
            "'${description.name}' declares permission '${permission.name}', which is " +
                "already registered"
        )
        continue
      }
      server.pluginManager.addPermission(permission)
    }
  }
}
