package dev.propelmc.cli.config

import com.google.gson.annotations.SerializedName
import dev.propelmc.cli.sync.SyncPaths

/**
 * When a plugin that waits for its data starts in a fresh server, as it would in one that Paper
 * starts with all of them. Mirror of the companion's `LateStart`.
 */
enum class LateStart {
  /** Before there is a dev world, as it has `load: STARTUP`. */
  @SerializedName("before_world") BEFORE_WORLD,
  @SerializedName("before_plugin") BEFORE_PLUGIN,

  /** It builds on the developer's plugin. */
  @SerializedName("after_plugin") AFTER_PLUGIN,
}

/**
 * A plugin that is not in the snapshot, and gets its data before it starts. [reason] tells the user
 * what it has to do with theirs.
 */
class WaitingJar(val jar: PluginJar, val start: LateStart, val reason: String)

/**
 * A server's plugins, each list in the order to load them in: those [staying] start with the
 * server, and those [waiting] around the developer's plugin, once their data is there.
 */
class PluginSplit(
    val staying: List<PluginJar>,
    val waiting: List<WaitingJar>,
    /** Those of [staying] that Paper does not load without the developer's plugin, so never. */
    val neverStart: List<PluginJar>,
) {
  val waitingJars: List<PluginJar>
    get() = waiting.map { it.jar }
}

/**
 * Reads from the plugins' jars what the companion finds out once they run, and so spares the server
 * a start. The companion's `Dependencies` still decides where the jars do not tell enough, and
 * **mirrors this**.
 */
object PluginClassifier {

  /**
   * Splits [plugins] for the plugin [project], which is not one of them. Null when it takes a
   * server: two have the same name or file, of which it takes only one, or one has a name that
   * cannot be its directory's.
   */
  fun split(plugins: List<PluginJar>, project: PluginDescriptor): PluginSplit? {
    val names = plugins.map { it.descriptor.name }
    if (names.hasTwins() || plugins.map { it.fileName }.hasTwins()) return null
    if (!names.all(SyncPaths::isName)) return null
    val byName = plugins.byName()
    val all = byName.values.map { it.descriptor }
    val started = PluginGraph(all, project)
    val waiting = started.waiting { it.whenRunning != null }
    // Those that wait are loaded as Bukkit's, whatever they are to Paper.
    val graph =
        PluginGraph(
            all.map { if (it.name in waiting) checkNotNull(it.whenRunning) else it },
            project,
        )
    val reasons = started.reasons()
    val (late, early) = graph.inLoadOrder().partition { it.name in waiting }
    return PluginSplit(
        staying = early.map { byName.getValue(it.name) },
        waiting =
            late.map {
              WaitingJar(byName.getValue(it.name), graph.startOf(it), reasons.getValue(it.name))
            },
        neverStart = early.filter(started::needsProject).map { byName.getValue(it.name) },
    )
  }

  /** [plugins], each after those it builds on. */
  fun inLoadOrder(plugins: List<PluginJar>): List<PluginJar> {
    val byName = plugins.byName()
    val graph = PluginGraph(byName.values.map { it.descriptor }, project = null)
    return graph.inLoadOrder().map { byName.getValue(it.name) }
  }

  /** In the order that Paper finds them in, which decides where nothing else does. */
  private fun List<PluginJar>.byName() = sortedBy { it.fileName }.associateBy { it.descriptor.name }

  private fun List<String>.hasTwins() = distinctBy { it.lowercase() }.size != size
}
