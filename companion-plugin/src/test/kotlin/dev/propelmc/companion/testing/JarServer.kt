package dev.propelmc.companion.testing

import dev.propelmc.companion.DevPluginClassLoader
import dev.propelmc.companion.PluginInitContext
import dev.propelmc.companion.host.Dependencies
import java.io.File
import java.util.jar.JarFile
import java.util.logging.Logger
import org.bukkit.Server
import org.bukkit.command.PluginCommandYamlParser
import org.bukkit.event.EventHandler
import org.bukkit.event.Listener
import org.bukkit.event.server.ServerLoadEvent
import org.bukkit.event.world.WorldInitEvent
import org.bukkit.event.world.WorldLoadEvent
import org.bukkit.plugin.InvalidPluginException
import org.bukkit.plugin.Plugin
import org.bukkit.plugin.PluginDescriptionFile
import org.bukkit.plugin.PluginManager
import org.bukkit.plugin.UnknownDependencyException
import org.bukkit.plugin.java.JavaPlugin

/**
 * A server that loads plugins from the jars in its `plugins` directory, as Paper does: at its
 * [start], and later by `loadPlugin`, which calls a plugin's `onLoad` as well. Everything else is
 * [delegate]'s.
 */
internal class JarServer(private val delegate: Server, private val root: File) :
    Server by delegate {
  private val plugins = MinimalEnableManager(delegate.pluginManager)
  private val manager = JarPluginManager(plugins)

  override fun getPluginManager(): PluginManager = manager

  override fun getPluginsFolder(): File = File(root, "plugins").apply { mkdirs() }

  /** Loads the plugins named in [order] that are there, and then enables them. */
  fun start(vararg order: String) {
    for (jar in order.map { File(pluginsFolder, "$it.jar") }.filter { it.isFile }) {
      try {
        manager.loadPlugin(jar)
      } catch (_: UnknownDependencyException) {
        // As Paper, which only says so in its log.
      }
    }
    manager.plugins.forEach(manager::enablePlugin)
  }

  /** Makes the jar of a [SamplePlugin]. */
  fun install(name: String, yml: String = "", paperYml: String? = null): File =
      pluginJar(File(pluginsFolder, "$name.jar"), name, yml, paperYml = paperYml)

  /** Puts [plugin] in the place of the one of that name, as some do with themselves. */
  fun register(name: String, plugin: Plugin) {
    plugins.lookupNames[name.lowercase()] = plugin
  }

  private inner class JarPluginManager(private val plugins: MinimalEnableManager) :
      PluginManager by plugins {
    override fun loadPlugin(file: File): Plugin {
      @Suppress("DEPRECATION") // As older Papers have it.
      val description =
          JarFile(file).use { jar ->
            jar.getInputStream(jar.getJarEntry("plugin.yml")).use(::PluginDescriptionFile)
          }
      if (description.version == "unloadable") throw InvalidPluginException("made to fail")
      description.depend
          .firstOrNull { getPlugin(it) == null }
          ?.let { throw UnknownDependencyException("there is no $it") }
      val data = File(pluginsFolder, description.name)
      val context = PluginInitContext(this@JarServer, description, data, file)
      val loader =
          DevPluginClassLoader(
              arrayOf(file.toURI().toURL()),
              javaClass.classLoader,
              this,
              context,
          )
      val plugin =
          loader.loadClass(description.main).getDeclaredConstructor().newInstance() as JavaPlugin
      register(plugin.name, plugin)
      plugin.description.provides.forEach { register(it, plugin) }
      plugin.onLoad()
      return plugin
    }

    override fun enablePlugin(plugin: Plugin) {
      if (!plugin.isEnabled) {
        commandMap.registerAll(plugin.name, PluginCommandYamlParser.parse(plugin))
      }
      plugins.enablePlugin(plugin)
    }
  }
}

/** What every [SamplePlugin] did, in order. Not in their jars, so all of them share it. */
internal object SampleLog {
  val events = mutableListOf<String>()
  var onLoad: (JavaPlugin) -> Unit = {}

  fun reset() {
    events.clear()
    onLoad = {}
  }
}

/** Says what is in its `data.txt` at each step. Its version says what it fails at. */
open class SamplePlugin : JavaPlugin(), Listener {
  private val data: String
    get() = File(dataFolder, "data.txt").takeIf { it.isFile }?.readText() ?: "nothing"

  override fun onLoad() {
    SampleLog.events += "load $name with $data"
    SampleLog.onLoad(this)
  }

  override fun onEnable() {
    SampleLog.events += "enable $name with $data"
    @Suppress("DEPRECATION") check(description.version != "failing") { "made to fail" }
    server.pluginManager.registerEvents(this, this)
  }

  override fun onDisable() {
    SampleLog.events += "disable $name"
  }

  @EventHandler
  fun onWorldInit(event: WorldInitEvent) {
    SampleLog.events += "$name hears ${event.eventName} of ${event.world.name}"
  }

  @EventHandler
  fun onWorldLoad(event: WorldLoadEvent) {
    SampleLog.events += "$name hears ${event.eventName} of ${event.world.name}"
  }

  @EventHandler
  fun onServerLoad(event: ServerLoadEvent) {
    SampleLog.events += "$name hears ${event.type}"
    @Suppress("DEPRECATION") check(description.version != "deaf") { "made to fail" }
  }
}

/** For what has nothing to do with them: there are none. */
internal fun noDependencies(server: Server) =
    Dependencies(server, Logger.getLogger("dependencies"), File("not-there"))
