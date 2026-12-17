@file:Suppress("DEPRECATION") // Bukkit deprecates plugin.yml's own types, which older Papers have

package dev.propelmc.companion.host

import com.google.gson.Gson
import com.google.gson.JsonParseException
import dev.propelmc.companion.sync.SyncPaths
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.jar.JarFile
import java.util.logging.Level
import java.util.logging.Logger
import org.bukkit.Server
import org.bukkit.event.server.ServerLoadEvent
import org.bukkit.help.GenericCommandHelpTopic
import org.bukkit.plugin.InvalidDescriptionException
import org.bukkit.plugin.InvalidPluginException
import org.bukkit.plugin.Plugin
import org.bukkit.plugin.PluginLoadOrder
import org.bukkit.plugin.UnknownDependencyException

/**
 * The plugins that the developer's plugin builds on, whose data the project keeps as it keeps the
 * plugin's own.
 *
 * A plugin reads its data as it is loaded and enabled, and writes it from memory from then on. One
 * that the snapshot already runs would not see what the CLI sends, and overwrite it. Nor can it be
 * started over: Paper closes the class loader of a plugin that it disables. So these plugins are
 * not in the snapshot at all, only their jars are, and they start once in the life of a server.
 *
 * Their jars wait in [directory], out of Paper's sight, and in a restored server [start] puts them
 * back, once their data and the world are there and right before the developer's plugin. They get
 * there in one of two ways. Where the CLI can tell who they are, it puts them there with their
 * list, and the server starts only once before its snapshot. Where it can't, or where they need a
 * first start, Propel starts the server twice: once with the network, where the plugins download
 * what they need and make their files, and once more for the snapshot. As the first one stops,
 * [setAside] moves them.
 *
 * **The CLI's `PluginClassifier` mirrors [find], [setAside] and the order**: the same plugins have
 * to wait either way.
 *
 * In native mode nothing is set aside, as all data is in the server from the start.
 *
 * Main thread only, but for [names].
 */
class Dependencies(
    private val server: Server,
    private val logger: Logger,
    private val directory: File,
    /** Whether the plugins are to be [set aside][setAside] as the server stops. */
    private val wait: Boolean = System.getProperty(WAIT_PROPERTY).toBoolean(),
) {

  /** One plugin whose jar is in [directory]. Mirror of the CLI's `BaseSnapshotPreparer.Waiting`. */
  private class Waiting(
      val name: String = "",
      val jar: String = "",
      val provides: List<String> = emptyList(),
  ) {
    /** Whether `depend: [wanted]` means this one, by Bukkit's rules. */
    fun goesBy(wanted: String) = (provides + name).any { it.equals(wanted, ignoreCase = true) }
  }

  /** Their names in the order they load in. Each is one directory's name. */
  @Volatile
  var names: List<String> = emptyList()
    private set

  private var waiting = emptyList<Waiting>()
  private var running = emptySet<String>()

  /** Whether they run by now, so that nothing can replace their files any more. */
  var haveStarted = false
    private set

  private val list = File(directory, LIST)
  private val paperDependencies = mutableMapOf<Plugin, PaperDependencies>()

  /** The server has started, and has every plugin that it loads itself. */
  fun serverStarted(companion: Plugin) {
    if (list.isFile) {
      waiting = readList().filter { server.pluginManager.getPlugin(it.name) == null }
      names = waiting.map { it.name }
    } else if (!wait) {
      names = find(companion).map { it.name }
      haveStarted = true
      running = names.filter(::isEnabled).toSet()
    }
  }

  private fun readList(): List<Waiting> =
      try {
        GSON.fromJson(list.readText(), Array<Waiting>::class.java).orEmpty().toList()
      } catch (e: JsonParseException) {
        logger.log(Level.WARNING, "Cannot tell which plugins were set aside", e)
        emptyList()
      }

  // ── Who they are ────────────────────────────────────────────────────

  /**
   * The developer's `depend` and `softdepend`, which the CLI made [companion]'s own, with
   * everything those build on and whatever else builds on one of them, as it must not start before
   * that one.
   *
   * Where they wait, not a plugin with `load: STARTUP`. It is there before the worlds are, so it
   * cannot wait for them, and its data starts over with every server. Nobody has to wait because of
   * it, either.
   */
  private fun find(companion: Plugin): List<Plugin> {
    val others =
        server.pluginManager.plugins.filter {
          it.name != companion.name && !(wait && startsEarly(it)) && SyncPaths.isName(it.name)
        }
    val wanted = mutableSetOf<Plugin>()
    fun wantAll(plugins: List<Plugin>) {
      for (plugin in plugins) if (plugin in others && wanted.add(plugin)) wantAll(buildsOn(plugin))
    }
    wantAll(buildsOn(companion))
    do {
      val more = others.filter { it !in wanted && buildsOn(it).any(wanted::contains) }
      wanted += more
    } while (more.isNotEmpty())
    return others.filter(wanted::contains)
  }

  /**
   * Its own `depend` and `softdepend`, and whoever says `loadbefore` about it. Paper minds the case
   * in the latter alone.
   */
  private fun buildsOn(plugin: Plugin): List<Plugin> {
    val manager = server.pluginManager
    val names = plugin.description.provides + plugin.name
    val used = plugin.description.softDepend + askedForBy(plugin).optional
    return dependsOn(plugin) +
        used.mapNotNull(manager::getPlugin) +
        manager.plugins.filter { it != plugin && it.description.loadBefore.any(names::contains) }
  }

  private fun dependsOn(plugin: Plugin): List<Plugin> =
      (plugin.description.depend + askedForBy(plugin).required).mapNotNull(
          server.pluginManager::getPlugin
      )

  private fun askedForBy(plugin: Plugin): PaperDependencies =
      paperDependencies.getOrPut(plugin) {
        sourceOf(plugin)?.let(PaperDependencies::of) ?: PaperDependencies.NONE
      }

  private fun startsEarly(plugin: Plugin) = plugin.description.load == PluginLoadOrder.STARTUP

  // ── Set aside ───────────────────────────────────────────────────────

  /**
   * The server stops. If the next one is for the snapshot, the plugins are stopped right away, as
   * Paper would next, and it will not find them.
   */
  fun setAside(companion: Plugin) {
    if (!wait || list.exists()) return
    val plugins = server.pluginManager.plugins.toList()
    val jars = find(companion).mapNotNull { plugin -> jarOf(plugin)?.let { plugin to it } }.toMap()
    val leaving = inLoadOrder(jars.keys)
    // Whoever stays must find the plugins it builds on. They stay with it, and what those build on.
    do {
      val needed = (plugins - leaving.toSet() - companion).flatMap(::needs).toSet()
    } while (leaving.removeAll(needed))
    if (leaving.isEmpty()) return

    leaving.asReversed().forEach(server.pluginManager::disablePlugin)
    try {
      Files.createDirectories(directory.toPath())
      // Paper's own copy where it has made one, which it does not have to translate again.
      for (plugin in leaving) jars.getValue(plugin).let { it.copyTo(aside(it.name), true) }
      val entries = leaving.map {
        Waiting(it.name, jars.getValue(it).name, it.description.provides)
      }
      val unfinished = File(directory, "$LIST.tmp").apply { writeText(GSON.toJson(entries)) }
      Files.move(unfinished.toPath(), list.toPath(), ATOMIC_MOVE)
      entries.forEach { Files.delete(inPlugins(it.jar).toPath()) }
    } catch (e: IOException) {
      logger.log(Level.WARNING, "Could not set ${leaving.joinToString { it.name }} aside", e)
    }
  }

  /**
   * [plugins] as the server has them, but each after its `depend`. Paper is not that strict with a
   * circle when it loads all of them at once, and refuses the plugin when it loads one at a time.
   */
  private fun inLoadOrder(plugins: Set<Plugin>): MutableList<Plugin> {
    val ordered = mutableListOf<Plugin>()
    val begun = mutableSetOf<Plugin>()
    fun load(plugin: Plugin) {
      if (plugin !in plugins || !begun.add(plugin)) return
      dependsOn(plugin).forEach(::load)
      ordered += plugin
    }
    plugins.forEach(::load)
    return ordered
  }

  /** What [plugin] cannot start without, or would start differently. */
  private fun needs(plugin: Plugin): List<Plugin> =
      // A plugin with an early start is enabled before all others. At best it finds them loaded and
      // not yet enabled, so only a missing `depend` makes a difference to it.
      if (startsEarly(plugin)) dependsOn(plugin) else buildsOn(plugin)

  /** The jar that Paper loaded [plugin] from, or null for one that it cannot load later. */
  private fun jarOf(plugin: Plugin): File? =
      sourceOf(plugin)
          ?.takeIf { inPlugins(it.name).isFile }
          ?.takeUnless { JarFile(it).use { jar -> jar.getEntry(PAPER_PLUGIN_YML) != null } }

  private fun sourceOf(plugin: Plugin): File? =
      plugin.javaClass.protectionDomain
          ?.codeSource
          ?.location
          ?.takeIf { it.protocol == "file" }
          ?.let { File(it.toURI()) }
          ?.takeIf { it.isFile }

  private fun aside(jar: String) = File(directory, jar)

  private fun inPlugins(jar: String) = File(server.pluginsFolder, jar)

  // ── Start ───────────────────────────────────────────────────────────

  /**
   * Loads and enables what waits, as Paper does with the plugins it finds. Does nothing the second
   * time. What fails is in the log, and [failedOf] tells.
   */
  fun start() {
    if (haveStarted) return
    haveStarted = true
    waiting.forEach(::load)
    val permissions = PermissionRegistrar(server, logger)
    // As the server has them now: a plugin may put another in its place as it is loaded.
    val loaded = names.mapNotNull(server.pluginManager::getPlugin)
    for (plugin in loaded) {
      permissions.register(plugin.description)
      server.pluginManager.enablePlugin(plugin)
    }
    running = names.filter(::isEnabled).toSet()
    if (loaded.isEmpty()) return
    loaded.forEach(::addHelp)
    BrigadierSync.sync(server)
  }

  /** Paper fills `/help` once, as it starts. */
  private fun addHelp(plugin: Plugin) {
    for (name in plugin.description.commands.keys) {
      val command = server.getPluginCommand("${plugin.name}:$name".lowercase()) ?: continue
      server.helpMap.addTopic(GenericCommandHelpTopic(command))
    }
  }

  private fun load(entry: Waiting) {
    val problem =
        try {
          val jar = inPlugins(entry.jar)
          Files.move(aside(entry.jar).toPath(), jar.toPath(), REPLACE_EXISTING)
          // This calls its onLoad as well.
          server.pluginManager.loadPlugin(jar)
          return
        } catch (e: IOException) {
          e
        } catch (e: InvalidPluginException) {
          e
        } catch (e: InvalidDescriptionException) {
          e
        } catch (e: UnknownDependencyException) {
          e
        }
    logger.log(Level.SEVERE, "Could not load ${entry.name}", problem)
  }

  /**
   * Whether [name] came up in this server. The data of one that did not is whatever it left there
   * as it failed, and must not replace what it was given.
   */
  fun cameUp(name: String): Boolean = name in running

  /**
   * The first plugin that [wanted], a `depend`, asks for and that is here but did not come up,
   * whether it waited or started with the server. One that nobody installed is not here.
   */
  fun failedOf(wanted: Collection<String>): String? = wanted.firstNotNullOfOrNull { name ->
    val plugin = server.pluginManager.getPlugin(name)
    if (plugin != null) plugin.name.takeUnless { plugin.isEnabled }
    else waiting.find { it.goesBy(name) }?.name
  }

  /**
   * Tells the plugins that waited, and [plugin], that the server has loaded. Paper did so when it
   * started, and a plugin may leave a part of its own start to that.
   */
  fun announceServerLoad(plugin: Plugin) {
    val late = names + plugin.name
    val event = ServerLoadEvent(ServerLoadEvent.LoadType.STARTUP)
    val listeners = event.handlers.registeredListeners.filter { it.plugin.name in late }
    tellLate(event, listeners, server.pluginManager, logger)
  }

  private fun isEnabled(name: String) = server.pluginManager.getPlugin(name)?.isEnabled == true

  companion object {
    /**
     * A system property of the server's, set when the snapshot is for a plugin that is loaded
     * later. Mirror of the CLI's `RecipeSynthesizer.WAIT_PROPERTY`.
     */
    const val WAIT_PROPERTY = "propel-dev.dependencies-wait"

    /**
     * In the server's `.propel-dev`. With that, mirror of the CLI's
     * `RecipeSynthesizer.WAITING_DIR`.
     */
    const val DIRECTORY = "waiting"

    /** In [DIRECTORY]. Mirror of the CLI's `RecipeSynthesizer.WAITING_LIST_NAME`. */
    private const val LIST = "plugins.json"
    private val GSON = Gson()
  }
}
