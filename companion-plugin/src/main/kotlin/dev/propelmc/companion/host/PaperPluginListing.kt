package dev.propelmc.companion.host

import java.lang.reflect.Constructor
import java.lang.reflect.Method
import java.nio.file.Path
import java.util.jar.JarFile
import org.bukkit.plugin.PluginDescriptionFile

/**
 * The list behind Paper's `/plugins`. It has the *providers* that the server found in its jars, not
 * the plugins that run (which are `getPlugins()`, see [ReflectionProbe.pluginList]), so a plugin
 * that the host loads is in there only when it gets a provider of its own.
 *
 * Verified on the shipped 1.21.11 jar: the command goes through what `LaunchEntryPointHandler` has
 * registered for `Entrypoint.PLUGIN`, and shows a `SpigotPluginProvider` that is `INITIALIZED` in
 * green or red by whether its plugin is enabled. Registering one after the start only adds it to
 * that list.
 */
class PaperPluginListing
private constructor(
    private val newProvider: Constructor<*>,
    private val setStatus: Method,
    private val initialized: Any,
    private val handler: Any,
    private val register: Method,
    private val entrypoint: Any,
) {
  /** Lists the plugin that [description] is of. [source] need not exist: only its name is shown. */
  fun add(description: PluginDescriptionFile, source: Path) {
    // Not from the factory, which would run the plugin's `paper-plugin-loader`. Its jar is for
    // creating the plugin, which nobody does here.
    val provider = newProvider.newInstance(source, null, description, null)
    setStatus.invoke(provider, initialized)
    register.invoke(handler, entrypoint, provider)
  }

  internal companion object {
    private const val PLUGIN = "io.papermc.paper.plugin"

    /** Null where the server has no such list, or keeps it in another way. */
    fun of(server: ClassLoader?): PaperPluginListing? {
      fun type(name: String) = Class.forName("$PLUGIN.$name", true, server)
      return try {
        val handler = type("entrypoint.LaunchEntryPointHandler")
        val entrypoint = type("entrypoint.Entrypoint")
        val status = type("provider.ProviderStatus")
        val newProvider =
            type("provider.type.spigot.SpigotPluginProvider")
                .getDeclaredConstructor(
                    Path::class.java,
                    JarFile::class.java,
                    PluginDescriptionFile::class.java,
                    List::class.java,
                )
        if (!newProvider.trySetAccessible()) return null
        PaperPluginListing(
            newProvider,
            type("provider.ProviderStatusHolder").getMethod("setStatus", status),
            status.getField("INITIALIZED").get(null),
            handler.getField("INSTANCE").get(null),
            handler.getMethod("register", entrypoint, type("provider.PluginProvider")),
            entrypoint.getField("PLUGIN").get(null),
        )
      } catch (_: ReflectiveOperationException) {
        null
      } catch (_: LinkageError) {
        null
      }
    }
  }
}
