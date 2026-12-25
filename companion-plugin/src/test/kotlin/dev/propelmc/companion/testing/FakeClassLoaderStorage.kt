package dev.propelmc.companion.testing

import io.papermc.paper.plugin.provider.classloader.ClassLoaderAccess
import io.papermc.paper.plugin.provider.classloader.ConfiguredPluginClassLoader
import io.papermc.paper.plugin.provider.classloader.PaperClassLoaderStorage
import io.papermc.paper.plugin.provider.classloader.PluginClassLoaderGroup
import org.bukkit.plugin.java.PluginClassLoader

/** Stands in for paper-server's, which paper-api finds as a service: whose classes others see. */
class FakeClassLoaderStorage : PaperClassLoaderStorage {
  override fun registerUnsafePlugin(loader: ConfiguredPluginClassLoader): Boolean =
      registered.add(loader)

  override fun unregisterClassloader(loader: ConfiguredPluginClassLoader) {
    registered -= loader
  }

  override fun registerSpigotGroup(loader: PluginClassLoader): PluginClassLoaderGroup =
      throw NotImplementedError()

  override fun registerOpenGroup(loader: ConfiguredPluginClassLoader): PluginClassLoaderGroup =
      throw NotImplementedError()

  override fun registerAccessBackedGroup(
      loader: ConfiguredPluginClassLoader,
      access: ClassLoaderAccess,
  ): PluginClassLoaderGroup = throw NotImplementedError()

  companion object {
    val registered = mutableSetOf<ConfiguredPluginClassLoader>()
  }
}
