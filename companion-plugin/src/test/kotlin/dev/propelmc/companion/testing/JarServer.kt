package dev.propelmc.companion.testing

import dev.propelmc.companion.DevPluginClassLoader
import dev.propelmc.companion.PluginInitContext
import dev.propelmc.companion.host.Dependencies
import java.io.File
import java.util.jar.JarEntry
import java.util.jar.JarFile
import java.util.jar.JarOutputStream
import java.util.logging.Logger
import org.bukkit.Server
import org.bukkit.event.EventHandler
import org.bukkit.event.HandlerList
import org.bukkit.event.Listener
import org.bukkit.event.server.ServerLoadEvent
import org.bukkit.plugin.InvalidPluginException
import org.bukkit.plugin.Plugin
import org.bukkit.plugin.PluginDescriptionFile
import org.bukkit.plugin.PluginManager
import org.bukkit.plugin.java.JavaPlugin

/**
 * A server that loads plugins from the jars in its `plugins` directory, as Paper does: at its
 * [start], and later by `loadPlugin`, which calls a plugin's `onLoad` as well. Everything else is
 * [delegate]'s.
 */
internal class JarServer(private val delegate: Server, private val root: File) :
    Server by delegate {
  private val manager = JarPluginManager(delegate.pluginManager)

  override fun getPluginManager(): PluginManager = manager

  override fun getPluginsFolder(): File = File(root, "plugins").apply { mkdirs() }

  /** Loads the plugins named in [order] that are there, and then enables them. */
  fun start(vararg order: String) {
    val jars = order.map { File(pluginsFolder, "$it.jar") }.filter { it.isFile }
    jars.forEach(manager::loadPlugin)
    manager.plugins.forEach(manager::enablePlugin)
  }

  /** Makes the jar of a [SamplePlugin]. */
  fun install(name: String, yml: String = "", paperPlugin: Boolean = false): File =
      sampleJar(File(pluginsFolder, "$name.jar"), name, yml, paperPlugin)

  /** Puts [plugin] in the place of the one of that name, as some do with themselves. */
  fun register(name: String, plugin: Plugin) {
    manager.byName[name] = plugin
  }

  private inner class JarPluginManager(mock: PluginManager) : PluginManager by mock {
    val byName = linkedMapOf<String, Plugin>()

    override fun getPlugin(name: String): Plugin? = byName[name]

    override fun getPlugins(): Array<Plugin> = byName.values.toTypedArray()

    override fun loadPlugin(file: File): Plugin {
      @Suppress("DEPRECATION") // As older Papers have it.
      val description =
          JarFile(file).use { jar ->
            jar.getInputStream(jar.getJarEntry("plugin.yml")).use(::PluginDescriptionFile)
          }
      if (description.version == "unloadable") throw InvalidPluginException("made to fail")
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
      byName[plugin.name] = plugin
      plugin.onLoad()
      return plugin
    }

    override fun enablePlugin(plugin: Plugin) {
      if (plugin !is JavaPlugin || plugin.isEnabled) return
      try {
        plugin.isEnabled = true
      } catch (_: IllegalStateException) {
        plugin.isEnabled = false // As Paper does: log, and leave the plugin disabled.
      }
    }

    override fun disablePlugin(plugin: Plugin) {
      if (plugin !is JavaPlugin || !plugin.isEnabled) return
      plugin.isEnabled = false
      HandlerList.unregisterAll(plugin)
    }
  }

  companion object {
    fun sampleJar(
        jar: File,
        name: String,
        yml: String = "",
        paperPlugin: Boolean = false,
    ): File {
      val main = SamplePlugin::class.java
      val classFile = main.name.replace('.', '/') + ".class"
      JarOutputStream(jar.outputStream()).use { out ->
        out.putNextEntry(JarEntry(classFile))
        out.write(main.classLoader.getResourceAsStream(classFile)!!.use { it.readBytes() })
        out.putNextEntry(JarEntry("plugin.yml"))
        val version = if ("version:" in yml) "" else "version: 1\n"
        out.write("name: $name\nmain: ${main.name}\n$version$yml".toByteArray())
        if (paperPlugin) out.putNextEntry(JarEntry("paper-plugin.yml"))
      }
      return jar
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
  fun onServerLoad(event: ServerLoadEvent) {
    SampleLog.events += "$name hears ${event.type}"
    @Suppress("DEPRECATION") check(description.version != "deaf") { "made to fail" }
  }
}

/** For what has nothing to do with them: there are none. */
internal fun noDependencies(server: Server) =
    Dependencies(server, Logger.getLogger("dependencies"), File("not-there"), wait = false)
