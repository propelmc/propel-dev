package dev.propelmc.companion.testing

import dev.propelmc.companion.DevPluginClassLoader
import dev.propelmc.companion.PluginInitContext
import dev.propelmc.companion.host.Dependencies
import io.papermc.paper.SparksFly
import java.io.File
import java.lang.reflect.InvocationTargetException
import java.util.jar.JarFile
import java.util.logging.Logger
import me.lucko.spark.bukkit.BukkitSparkPlugin
import org.bukkit.Server
import org.bukkit.command.PluginCommandYamlParser
import org.bukkit.command.SimpleCommandMap
import org.bukkit.event.EventHandler
import org.bukkit.event.Listener
import org.bukkit.event.server.ServerLoadEvent
import org.bukkit.event.world.WorldInitEvent
import org.bukkit.event.world.WorldLoadEvent
import org.bukkit.plugin.Plugin
import org.bukkit.plugin.PluginDescriptionFile
import org.bukkit.plugin.PluginManager
import org.bukkit.plugin.SimplePluginManager
import org.bukkit.plugin.java.JavaPlugin

/**
 * A server that loads plugins from the jars in its `plugins` directory, as Paper does: at its
 * [start], and later by its own manager's `loadPlugins`. That one is behind Bukkit's, as with
 * Paper. One [from before 1.20.5][isOld] only knows how to load a directory. Everything else is
 * [delegate]'s.
 */
internal class JarServer(
    private val delegate: Server,
    private val root: File,
    private val isOld: Boolean = false,
) : Server by delegate {
  private val manager = JarPluginManager()

  /** The order that it constructs plugins in, whatever order it is given them in. */
  var orderOf: (List<File>) -> List<File> = { it }

  private val bukkits =
      SimplePluginManager(delegate, SimpleCommandMap(delegate, mutableMapOf())).also {
        MinimalEnableManager.plantIn(it, manager)
      }

  override fun getPluginManager(): PluginManager = bukkits

  override fun getPluginsFolder(): File = File(root, "plugins").apply { mkdirs() }

  /** Loads the plugins named in [order] that are there, and then enables them. */
  fun start(vararg order: String) {
    manager.load(order.map { File(pluginsFolder, "$it.jar") }.filter { it.isFile })
    pluginManager.plugins.forEach(manager::enablePlugin)
  }

  /** Loads the plugin in [jar], and enables it. */
  fun run(jar: File) = manager.load(listOf(jar)).forEach(manager::enablePlugin)

  /** Makes the jar of a [SamplePlugin], or of another [main]. */
  fun install(
      name: String,
      yml: String = "",
      paperYml: String? = null,
      main: Class<*> = SamplePlugin::class.java,
  ): File = pluginJar(File(pluginsFolder, "$name.jar"), name, yml, main, paperYml)

  /** Puts [plugin] in the place of the one of that name, as some do with themselves. */
  fun register(name: String, plugin: Plugin) {
    manager.lookupNames[name.lowercase()] = plugin
  }

  private inner class JarPluginManager : MinimalEnableManager(delegate.pluginManager) {
    override fun loadPlugins(p0: Array<File>): Array<Plugin> {
      if (isOld) throw NoSuchMethodError("loadPlugins")
      return load(p0.toList())
    }

    override fun loadPlugins(p0: File): Array<Plugin> =
        load(p0.listFiles().orEmpty().sortedBy { describe(it).depend.size })

    /** What fails is left out: Paper only says so in its log. */
    fun load(jars: List<File>): Array<Plugin> {
      val constructed = orderOf(jars).mapNotNull(::construct)
      for (plugin in constructed) {
        try {
          plugin.onLoad()
        } catch (_: LinkageError) {}
      }
      return constructed.toTypedArray()
    }

    @Suppress("DEPRECATION") // As older Papers have it.
    private fun describe(jar: File): PluginDescriptionFile =
        JarFile(jar).use {
          it.getInputStream(it.getJarEntry("plugin.yml")).use(::PluginDescriptionFile)
        }

    private fun construct(jar: File): Plugin? {
      val description = describe(jar)
      if (description.version == "unloadable" || isBundledSpark(description)) return null
      if (description.depend.any { getPlugin(it) == null }) return null
      val data = File(pluginsFolder, description.name)
      val context = PluginInitContext(this@JarServer, description, data, jar)
      val urls = arrayOf(jar.toURI().toURL())
      val loader = DevPluginClassLoader(urls, javaClass.classLoader, this, context)
      val plugin =
          try {
            loader.loadClass(description.main).getDeclaredConstructor().newInstance() as JavaPlugin
          } catch (_: InvocationTargetException) {
            return null
          }
      register(plugin.name, plugin)
      plugin.description.provides.forEach { register(it, plugin) }
      return plugin
    }

    private fun isBundledSpark(description: PluginDescriptionFile) =
        description.main == BukkitSparkPlugin::class.java.name && !SparksFly.isPreferred

    override fun enablePlugin(plugin: Plugin) {
      if (!plugin.isEnabled) {
        commandMap.registerAll(plugin.name, PluginCommandYamlParser.parse(plugin))
      }
      super.enablePlugin(plugin)
    }
  }
}

/** What every [SamplePlugin] did, in order. Not in their jars, so all of them share it. */
internal object SampleLog {
  val events = mutableListOf<String>()
  var onLoad: (JavaPlugin) -> Unit = {}
  var onEnable: () -> Unit = {}
  var isOpen = false

  fun reset() {
    events.clear()
    onLoad = {}
    onEnable = {}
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
    SampleLog.onEnable()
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

/**
 * Others can give themselves to this one as it is constructed, and until its `onLoad`, like the
 * parts of ViaVersion.
 */
open class OpenPlugin : JavaPlugin() {
  init {
    SampleLog.isOpen = true
  }

  override fun onLoad() {
    SampleLog.isOpen = false
  }
}

/** Gives itself to an [OpenPlugin] as it is constructed. */
open class GivingPlugin : JavaPlugin() {
  init {
    check(SampleLog.isOpen) { "nobody takes it any more" }
  }
}

/** For what has nothing to do with them: there are none. */
internal fun noDependencies(server: Server) =
    Dependencies(server, Logger.getLogger("dependencies"), File("not-there"))
