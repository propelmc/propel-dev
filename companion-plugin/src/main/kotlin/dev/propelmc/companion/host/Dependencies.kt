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
import java.util.logging.Level
import java.util.logging.Logger
import org.bukkit.Server
import org.bukkit.plugin.Plugin
import org.bukkit.plugin.PluginLoadOrder

/** One plugin whose jar waits for its data. Mirror of the CLI's `WaitingPlugin`. */
class WaitingPlugin(
    val name: String = "",
    val jar: String = "",
    val start: LateStart = LateStart.BEFORE_PLUGIN,
    val provides: List<String> = emptyList(),
) {
  /** Whether `depend: [wanted]` means this one, by Bukkit's rules. */
  fun goesBy(wanted: String) = (provides + name).any { it.equals(wanted, ignoreCase = true) }
}

/**
 * The plugins that the developer's plugin builds on, or that build on it, whose data the project
 * keeps as it keeps the plugin's own.
 *
 * A plugin reads its data as it is loaded and enabled, and writes it from memory from then on. One
 * that the snapshot already runs would not see what the CLI sends, and overwrite it. Nor can it be
 * started over: Paper closes the class loader of a plugin that it disables. So these plugins are
 * not in the snapshot at all, only their jars are, and they start once in the life of a server.
 *
 * Their jars wait in [directory], out of Paper's sight, and once their data is there they start in
 * a restored server as they do when Paper starts with all of them: those with `load: STARTUP`
 * [before the dev world][startBeforeWorld], then [all others][startBeforePlugin] but those that
 * build on the developer's plugin, which come [after it][startAfterPlugin].
 *
 * The jars get there in one of three ways. Where the CLI can tell who they are, the server starts
 * only once before its snapshot: either without any of the project's plugins, and the CLI sends
 * those that wait to each restored server ([haveWait]), or with their jars and their [LIST] in its
 * files. Where the CLI can't tell, or where they need a first start, Propel starts the server
 * twice: once with the network, where the plugins download what they need and make their files, and
 * once more for the snapshot. As the first one stops, [setAside] moves them. All it has to go by is
 * the [PROJECT] file.
 *
 * A server that is to know no project may have that first start as well, for the plugins of a
 * [DOWNLOADING] list. They are [taken out][removeDownloading] of it, and only what they made stays.
 *
 * A server with neither file is one in native mode, where all data is there from the start, or one
 * that has no plugins yet.
 *
 * Main thread only, but for [names].
 */
class Dependencies(
    private val server: Server,
    private val logger: Logger,
    private val directory: File,
    /** Of the virtual machine. All that Propel shows of a first start that failed is on it. */
    private val console: File = File("/dev/console"),
    /** Ends the server at once, as only a crash would. */
    private val exit: (code: Int) -> Unit = Runtime.getRuntime()::halt,
) {

  /** Their names in the order they load in. Each is one directory's name. */
  @Volatile
  var names: List<String> = emptyList()
    private set

  private var waiting = emptyList<WaitingPlugin>()
  private var running = emptySet<String>()
  private val loaded = mutableSetOf<LateStart>()
  private val enabled = mutableSetOf<LateStart>()

  /** The [names] that Paper has loaded, in its own order, by which it would enable them, too. */
  private val inPapersOrder = mutableListOf<String>()

  /** Who has a jar in `plugins` that Paper did not load as the server started. */
  private var refused = emptyList<HostNotRunning>()

  /** Whether the first of them run by now, so that nothing can replace their files any more. */
  var haveStarted = false
    private set

  /**
   * Whether the companion will load plugins, in this server or in those from its snapshot. Not in
   * native mode, where Paper has loaded them all once it has [started][serverStarted].
   */
  val areToCome: Boolean
    get() = !haveStarted || names.isEmpty()

  private val list = File(directory, LIST)
  private val project = File(directory, PROJECT)
  private val downloading = File(directory, DOWNLOADING)
  private val late = LatePlugins(server, logger)
  private val spark = BundledSpark(server)

  /** The server has started, and has every plugin that it loads itself. */
  fun serverStarted(companion: Plugin) {
    // Here, as it takes a look at every jar, and the snapshot is yet to be made.
    refused =
        InstalledPlugins(server)
            .find(except = companion)
            .filter { it.plugin == null }
            .map { HostNotRunning(it.node.name, it.jar?.name) }
    if (list.isFile) {
      takeNoteOfWaiting()
    } else if (!project.isFile) {
      names =
          server.pluginManager.plugins
              .map { it.name }
              .filter { it != companion.name && SyncPaths.isName(it) }
      haveStarted = true
      running = names.filter(::isEnabled).toSet()
    }
  }

  /**
   * Has [plugins], whose jars are in [directory] by now, wait in a server that has started without
   * them, and whose snapshot knows of none. They take the place of those sent before.
   */
  fun haveWait(plugins: List<WaitingPlugin>) {
    if (haveStarted && waiting.isNotEmpty()) {
      throw IOException("the plugins that start with the project's run already")
    }
    writeList(plugins)
    takeNoteOfWaiting()
    haveStarted = false
  }

  private fun takeNoteOfWaiting() {
    waiting =
        readList().filter {
          server.pluginManager.getPlugin(it.name) == null && !spark.isIn(aside(it.jar))
        }
    names = waiting.map { it.name }
  }

  private fun writeList(plugins: List<WaitingPlugin>) {
    Files.createDirectories(directory.toPath())
    val unfinished = File(directory, "$LIST.tmp").apply { writeText(GSON.toJson(plugins)) }
    Files.move(unfinished.toPath(), list.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
  }

  private fun readList(): List<WaitingPlugin> =
      try {
        GSON.fromJson(list.readText(), Array<WaitingPlugin>::class.java).orEmpty().toList()
      } catch (e: JsonParseException) {
        logger.log(Level.WARNING, "Cannot tell which plugins were set aside", e)
        emptyList()
      }

  // ── Set aside ───────────────────────────────────────────────────────

  /**
   * The server stops. If the next one is for the snapshot, the plugins are stopped right away, as
   * Paper would next, and it will not find them.
   */
  fun setAside(companion: Plugin) {
    if (downloading.isFile) return removeDownloading(companion)
    if (!project.isFile || list.exists()) return
    val leaving = leaving(companion)
    if (leaving.isEmpty()) return
    val loaded = leaving.mapNotNull { (installed) -> installed.plugin }
    loaded.asReversed().forEach(server.pluginManager::disablePlugin)
    try {
      for ((installed) in leaving) installed.jar?.let { it.copyTo(aside(it.name), true) }
      writeList(leaving.map { (_, entry) -> entry })
      for ((installed, entry) in leaving) {
        val jars = installed.twins.map { it.name } + entry.jar
        jars.forEach { Files.delete(inPlugins(it).toPath()) }
      }
    } catch (e: IOException) {
      logger.log(Level.WARNING, "Could not set ${leaving.joinToString { it.second.name }} aside", e)
    }
  }

  /**
   * The next start is without the jars that are listed. If one of the plugins did not come up, it
   * may not have got what it needs, and then nobody may start from this server. Only its exit code
   * tells Propel so, and its [console] tells the CLI who it was. Whether they run by now says
   * nothing: Paper may have stopped them already.
   */
  private fun removeDownloading(companion: Plugin) {
    try {
      val installed = InstalledPlugins(server).find(except = companion)
      val notRun = installed.map { it.node.name }.filterNot(::cameUp)
      if (notRun.isNotEmpty()) {
        for (name in notRun) {
          logger.severe(DID_NOT_RUN + name)
          if (console.canWrite()) console.appendText("$DID_NOT_RUN$name\n")
        }
        return exit(FAILED)
      }
      val jars = GSON.fromJson(downloading.readText(), Array<String>::class.java).orEmpty()
      // Or it would be there in every server that is to know no project.
      installed
          .find { it.jar != null && it.jar.name !in jars }
          ?.let { throw IOException("${it.jar} is not among those to take out") }
      val running = installed.mapNotNull { it.plugin }.toSet()
      server.pluginManager.plugins
          .filter { it in running }
          .asReversed()
          .forEach(server.pluginManager::disablePlugin)
      (jars.map(::inPlugins) + downloading).forEach { Files.delete(it.toPath()) }
    } catch (@Suppress("TooGenericExceptionCaught") e: Exception) { // Whatever it is.
      logger.log(Level.SEVERE, "Nobody can start from this server", e)
      exit(FAILED)
    }
  }

  /** Those that are to wait, in the order to load them in. **Mirrors the CLI's classifier.** */
  private fun leaving(companion: Plugin): List<Pair<InstalledPlugin, WaitingPlugin>> {
    val developed = readProject() ?: return emptyList()
    val installed = InstalledPlugins(server).find(except = companion).associateBy { it.node.name }
    val all = installed.values.map { it.node }
    val waiting =
        PluginGraph(all, developed).waiting { installed.getValue(it.name).whenRunning != null }
    val late = all.map { node ->
      installed.getValue(node.name).whenRunning?.takeIf { node.name in waiting } ?: node
    }
    val graph = PluginGraph(late, developed)
    return graph
        .inLoadOrder()
        .filter { it.name in waiting }
        .map { node ->
          val plugin = installed.getValue(node.name)
          val jar = checkNotNull(plugin.jar).name
          plugin to WaitingPlugin(node.name, jar, graph.startOf(node), node.provides)
        }
  }

  private fun readProject(): PluginNode? =
      try {
        GSON.fromJson(project.readText(), PluginNode::class.java)
      } catch (e: JsonParseException) {
        logger.log(Level.WARNING, "Cannot tell which plugin is developed here", e)
        null
      }

  private fun aside(jar: String) = File(directory, jar)

  private fun inPlugins(jar: String) = File(server.pluginsFolder, jar)

  // ── Start ───────────────────────────────────────────────────────────

  /**
   * Loads all that do not need the developer's plugin, and enables those of them that are there
   * before the worlds, the dev world above all. Like the two that follow, does nothing the second
   * time. What fails is in the log, and [failedOf] tells.
   */
  fun startBeforeWorld() {
    if (haveStarted) return
    haveStarted = true
    load(LateStart.BEFORE_WORLD, LateStart.BEFORE_PLUGIN)
    late.announceWorlds(enable(LateStart.BEFORE_WORLD))
  }

  /** Enables the others of them, once the developer's plugin is loaded. */
  fun startBeforePlugin() {
    startBeforeWorld()
    enable(LateStart.BEFORE_PLUGIN)
  }

  /** Loads those that build on the developer's plugin, which is loaded by now. */
  fun loadAfterPlugin() = load(LateStart.AFTER_PLUGIN)

  /** Enables those that build on the developer's plugin, which runs by now. */
  fun startAfterPlugin() {
    if (LateStart.AFTER_PLUGIN in enabled) return
    loadAfterPlugin()
    // Those with an early start still get to hear of the worlds, if not before everybody else.
    val early =
        enable(LateStart.AFTER_PLUGIN).filter {
          server.pluginManager.getPlugin(it)?.description?.load == PluginLoadOrder.STARTUP
        }
    late.announceWorlds(early)
  }

  /** Returns the names of those that were to be enabled. */
  private fun enable(start: LateStart): List<String> {
    if (!enabled.add(start)) return emptyList()
    val plugins = startingAt(start).map { it.name }.sortedBy(inPapersOrder::indexOf)
    if (plugins.isNotEmpty()) running = running + late.enable(plugins)
    return plugins
  }

  private fun startingAt(start: LateStart) = waiting.filter { it.start == start }

  /** Loads all that start at one of [starts], unless they are already. */
  private fun load(vararg starts: LateStart) {
    if (loaded.addAll(starts)) {
      val jars = waiting.filter { it.start in starts }.mapNotNull(::moveToPlugins)
      inPapersOrder += late.load(jars).map { it.name }
    }
  }

  /** Puts its jar where it belongs. Null where that fails, which is in the log. */
  private fun moveToPlugins(entry: WaitingPlugin): File? {
    val jar = inPlugins(entry.jar)
    return try {
      Files.move(aside(entry.jar).toPath(), jar.toPath(), REPLACE_EXISTING)
      JarDescriptor.giveBukkitForm(jar)
      jar
    } catch (e: IOException) {
      logger.log(Level.SEVERE, "Could not load ${entry.name}", e)
      null
    }
  }

  /**
   * Whether [name] came up in this server. The data of one that did not is whatever it left there
   * as it failed, and must not replace what it was given.
   */
  fun cameUp(name: String): Boolean = name in running

  /**
   * The first plugin that [wanted], a `depend`, asks for and that is here but did not come up,
   * whether it waited or started with the server. One that nobody installed is not here, and one
   * that is loaded and yet to be enabled has not failed.
   */
  fun failedOf(wanted: Collection<String>): String? = wanted.firstNotNullOfOrNull { name ->
    val plugin = server.pluginManager.getPlugin(name)
    val waited = waiting.find { it.goesBy(name) }
    if (plugin == null) waited?.name
    else plugin.name.takeUnless { plugin.isEnabled || waited != null && waited.start !in enabled }
  }

  /**
   * Whoever is installed in this server and does not run, but for those whose turn has not come.
   */
  fun notRunning(): List<HostNotRunning> {
    val (tried, toCome) = waiting.partition { it.start in enabled }
    val notLoaded =
        (tried.map { HostNotRunning(it.name, it.jar) } + refused).filter {
          server.pluginManager.getPlugin(it.name) == null
        }
    val loaded = server.pluginManager.plugins.map { HostNotRunning(it.name) }
    return (notLoaded + loaded)
        .filter { plugin -> !isEnabled(plugin.name) && toCome.none { it.name == plugin.name } }
        .distinctBy { it.name }
  }

  /**
   * All of them and the developer's plugin [plugin], each before those it needs itself, for whoever
   * is to stop them.
   */
  fun stopOrder(plugin: String): List<String> {
    if (plugin in names) return names.reversed() // Natively Paper has loaded it like the others.
    val after = startingAt(LateStart.AFTER_PLUGIN).map { it.name }
    return after.reversed() + plugin + (names - after.toSet()).reversed()
  }

  /** Tells the plugins that waited, and [plugin], that the server has loaded. */
  fun announceServerLoad(plugin: Plugin) = late.announceServerLoad(names + plugin.name)

  private fun isEnabled(name: String) = server.pluginManager.getPlugin(name)?.isEnabled == true

  companion object {
    /**
     * In the server's `.propel-dev`. With that, mirror of the CLI's
     * `RecipeSynthesizer.WAITING_DIR`.
     */
    const val DIRECTORY = "waiting"

    /** In [DIRECTORY]. Mirror of the CLI's `RecipeSynthesizer.WAITING_LIST_NAME`. */
    private const val LIST = "plugins.json"

    /** Likewise, of its `RecipeSynthesizer.PROJECT_NAME`: the developer's [PluginNode]. */
    private const val PROJECT = "project.json"

    /** Likewise, of its `RecipeSynthesizer.DOWNLOADING_NAME`: the names of jars in `plugins`. */
    private const val DOWNLOADING = "downloading.json"
    private const val FAILED = 1

    /** The name follows, and ends the line. Mirror of the CLI's `LayerZero.DID_NOT_RUN`. */
    private const val DID_NOT_RUN =
        "Nobody can start from this server, as this plugin did not run in it: "
    private val GSON = Gson()
  }
}
