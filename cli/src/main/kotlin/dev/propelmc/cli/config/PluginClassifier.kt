package dev.propelmc.cli.config

import dev.propelmc.cli.sync.SyncPaths

/**
 * A server's plugins by when they start, each list in the order to load them in. [staying] start
 * with the server, [waiting] right before the developer's plugin, when their data is there.
 */
class PluginSplit(val staying: List<PluginJar>, val waiting: List<PluginJar>)

/**
 * Reads from the plugins' jars what the companion finds out once they run, and so spares the server
 * a start. **Mirrors the companion's `Dependencies.find` and `setAside`**, which still decide where
 * the jars do not tell enough: the same plugins have to wait either way.
 */
object PluginClassifier {

  /**
   * Splits [plugins] for a plugin that builds on those called [buildsOn]. Null when that takes a
   * server: two have the same name or file, of which it takes only one, or one has a name that
   * cannot be its directory's.
   */
  fun split(plugins: List<PluginJar>, buildsOn: List<String>): PluginSplit? {
    val names = plugins.map { it.descriptor.name }
    if (names.hasTwins() || plugins.map { it.fileName }.hasTwins()) return null
    if (!names.all(SyncPaths::isName)) return null
    val all = Plugins(plugins)
    val waiting = all.ableToWait(all.wantedBy(buildsOn))
    val (late, early) = all.inLoadOrder().partition(waiting::contains)
    return PluginSplit(staying = early, waiting = late)
  }

  private fun List<String>.hasTwins() = distinctBy { it.lowercase() }.size != size

  private class Plugins(private val all: List<PluginJar>) {

    /** Who answers to [name]: whoever is called that, or else whoever says to provide it. */
    private fun find(name: String): PluginJar? =
        all.firstOrNull { it.descriptor.name.equals(name, ignoreCase = true) }
            ?: all.firstOrNull { it.goesBy(name) }

    private fun PluginJar.goesBy(wanted: String) =
        (descriptor.provides + descriptor.name).any { it.equals(wanted, ignoreCase = true) }

    /** Its `depend` and `softdepend`, and whoever says `loadbefore` about it. */
    private fun buildsOn(plugin: PluginJar): List<PluginJar> =
        (plugin.descriptor.depend + plugin.descriptor.softdepend).mapNotNull(::find) +
            all.filter {
              it != plugin && it.descriptor.loadbefore.any { name -> plugin.goesBy(name) }
            }

    /**
     * Those called [names], what they build on, and whoever else builds on one of them. Never one
     * with an early start, and nobody because of it.
     */
    fun wantedBy(names: List<String>): Set<PluginJar> {
      val others = all.filterNot { it.descriptor.startsEarly }
      val wanted = mutableSetOf<PluginJar>()
      fun wantAll(plugins: List<PluginJar>) {
        for (plugin in plugins) {
          if (plugin in others && wanted.add(plugin)) wantAll(buildsOn(plugin))
        }
      }
      wantAll(names.mapNotNull(::find))
      do {
        val more = others.filter { it !in wanted && buildsOn(it).any(wanted::contains) }
        wanted += more
      } while (more.isNotEmpty())
      return wanted
    }

    /**
     * [wanted] without those that have to be there when the server starts, and without what these
     * need themselves.
     */
    fun ableToWait(wanted: Set<PluginJar>): Set<PluginJar> {
      val leaving = wanted.filterNot { it.descriptor.isPaperPlugin }.toMutableSet()
      do {
        val needed = all.filter { it !in leaving }.flatMap(::needs).toSet()
      } while (leaving.removeAll(needed))
      return leaving
    }

    /** What [plugin] cannot start without, or would start differently. */
    private fun needs(plugin: PluginJar): List<PluginJar> =
        // One with an early start is enabled before all others. At best it finds them loaded and
        // not yet enabled, so only a missing `depend` makes a difference to it.
        if (plugin.descriptor.startsEarly) plugin.descriptor.depend.mapNotNull(::find)
        else buildsOn(plugin)

    /** Each after those it builds on. Where they do so in a circle, somebody has to be first. */
    fun inLoadOrder(): List<PluginJar> {
      val ordered = mutableListOf<PluginJar>()
      val begun = mutableSetOf<PluginJar>()
      fun load(plugin: PluginJar) {
        if (!begun.add(plugin)) return
        buildsOn(plugin).forEach(::load)
        ordered += plugin
      }
      all.sortedBy { it.fileName }.forEach(::load)
      return ordered
    }
  }
}
