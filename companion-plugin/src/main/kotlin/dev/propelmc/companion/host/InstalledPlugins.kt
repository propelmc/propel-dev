@file:Suppress("DEPRECATION") // Bukkit deprecates plugin.yml's own types, which older Papers have

package dev.propelmc.companion.host

import dev.propelmc.companion.sync.SyncPaths
import java.io.File
import org.bukkit.Server
import org.bukkit.plugin.Plugin
import org.bukkit.plugin.PluginDescriptionFile
import org.bukkit.plugin.PluginLoadOrder

/** A plugin that is in the server's `plugins`, whether Paper has loaded it or not. */
internal data class InstalledPlugin(
    val node: PluginNode,
    /**
     * What it is to a server that has started, or null when it cannot wait for one: only a starting
     * server loads it, it has no jar in `plugins`, or its name is no directory's.
     */
    val whenRunning: PluginNode?,
    /** The jar to load it from: Paper's own copy where it has made one. Null for no such plugin. */
    val jar: File?,
    /** Null where Paper has refused it, as it does with one whose `depend` is missing. */
    val plugin: Plugin?,
    /** More jars in `plugins` with a plugin of this name, of which Paper takes only one. */
    val twins: List<File> = emptyList(),
)

/**
 * Finds the [InstalledPlugin]s of a server that has started, but for a [BundledSpark]'s, which is
 * of no use there.
 */
internal class InstalledPlugins(private val server: Server) {
  private val spark = BundledSpark(server)
  private val translated = File(server.pluginsFolder, ".paper-remapped")

  /** By file name, without [except]. Each has a name of its own. */
  fun find(except: Plugin): List<InstalledPlugin> {
    val loaded = server.pluginManager.plugins.toList()
    val files = loaded.mapNotNull(::sourceOf).map { it.name }.toSet()
    val refused =
        server.pluginsFolder
            .listFiles { file -> file.isFile && file.name.endsWith(".jar", ignoreCase = true) }
            .orEmpty()
            .filter { it.name !in files && !it.name.startsWith('.') && !spark.isIn(it) }
            .mapNotNull(::describeRefused)
            .sortedBy { it.jar?.name }
    val byName = (loaded.map(::describe) + refused).groupBy { it.node.name.lowercase() }
    return byName.values
        .map { same -> same.first().copy(twins = same.drop(1).mapNotNull { it.jar }) }
        .filter { it.plugin != except }
        .sortedBy { it.jar?.name.orEmpty() }
  }

  private fun describe(plugin: Plugin): InstalledPlugin {
    val source = sourceOf(plugin)
    val said = source?.let(JarDescriptor::read)
    val node = said?.node ?: nodeOf(plugin.description)
    val jar = source?.takeIf { File(server.pluginsFolder, it.name).isFile }
    // Paper may have understood what we do not.
    val whenRunning = if (said == null) node else said.whenRunning
    return InstalledPlugin(
        node,
        whenRunning?.takeIf { jar != null && hasUsableName(it) },
        jar,
        plugin,
    )
  }

  private fun describeRefused(file: File): InstalledPlugin? {
    val jar = File(translated, file.name).takeIf { it.isFile } ?: file
    return JarDescriptor.read(jar)?.let { said ->
      val whenRunning = said.whenRunning?.takeIf(::hasUsableName)
      InstalledPlugin(said.node, whenRunning, jar, plugin = null)
    }
  }

  private fun hasUsableName(plugin: PluginNode) = SyncPaths.isName(plugin.name)

  private fun nodeOf(description: PluginDescriptionFile) =
      PluginNode(
          description.name,
          description.provides,
          description.depend,
          description.softDepend,
          description.loadBefore,
          startsEarly = description.load == PluginLoadOrder.STARTUP,
      )

  private fun sourceOf(plugin: Plugin): File? =
      plugin.javaClass.protectionDomain
          ?.codeSource
          ?.location
          ?.takeIf { it.protocol == "file" }
          ?.let { File(it.toURI()) }
          ?.takeIf { it.isFile }
}
