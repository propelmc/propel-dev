package io.papermc.paper.plugin.provider.type.spigot

import io.papermc.paper.plugin.provider.PluginProvider
import io.papermc.paper.plugin.provider.ProviderStatus
import io.papermc.paper.plugin.provider.ProviderStatusHolder
import java.nio.file.Path
import java.util.jar.JarFile
import org.bukkit.plugin.PluginDescriptionFile

/** Stands in for paper-server's, with the constructor that the host calls. */
class SpigotPluginProvider
internal constructor(
    val source: Path,
    val jar: JarFile?,
    val description: PluginDescriptionFile,
    val libraries: List<Path>?,
) : PluginProvider<Any>, ProviderStatusHolder {
  var status: ProviderStatus? = null
    private set

  override fun setStatus(status: ProviderStatus) {
    this.status = status
  }
}
