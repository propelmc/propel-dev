package dev.propelmc.cli.config

/**
 * Who of a server's plugins builds on whom, by what their descriptors say, and which of them have
 * to wait for their data because of the plugin [project] that is developed. [all] are the others,
 * each with a name of its own.
 *
 * **Mirror of the companion's `PluginGraph`**: the same plugins have to wait either way.
 */
internal class PluginGraph(
    private val all: List<PluginDescriptor>,
    private val project: PluginDescriptor?,
) {
  private val plugins = all + listOfNotNull(project)

  /** Who answers to [name]: whoever is called that, or else whoever says to provide it. */
  fun find(name: String): PluginDescriptor? =
      plugins.firstOrNull { it.name.equals(name, ignoreCase = true) }
          ?: plugins.firstOrNull { it.provides.any { to -> to.equals(name, ignoreCase = true) } }

  private fun dependsOn(plugin: PluginDescriptor) = plugin.depend.mapNotNull(::find)

  /**
   * Its `depend` and `softdepend`, and whoever says `loadbefore` about it. Paper minds the case in
   * the latter alone.
   */
  private fun buildsOn(plugin: PluginDescriptor): List<PluginDescriptor> {
    val names = plugin.provides + plugin.name
    return dependsOn(plugin) +
        plugin.softdepend.mapNotNull(::find) +
        plugins.filter { it != plugin && it.loadbefore.any(names::contains) }
  }

  /** [of], and all that [next] leads to from there. */
  private fun closure(
      of: PluginDescriptor?,
      next: (PluginDescriptor) -> List<PluginDescriptor>,
  ): Set<PluginDescriptor> {
    val found = mutableSetOf<PluginDescriptor>()
    fun add(plugin: PluginDescriptor) {
      if (found.add(plugin)) next(plugin).forEach(::add)
    }
    of?.let(::add)
    return found
  }

  /** [plugins], and whoever one of them does not start without, directly or not. */
  fun neededBy(plugins: List<PluginDescriptor>): Set<PluginDescriptor> =
      plugins.flatMapTo(mutableSetOf()) { closure(it, ::dependsOn) }

  /** [seeds], and whoever builds on one of them by [on], directly or not. */
  private fun withFollowers(
      seeds: Set<PluginDescriptor>,
      on: (PluginDescriptor) -> List<PluginDescriptor>,
  ): Set<PluginDescriptor> {
    val found = seeds.toMutableSet()
    do {
      val more = all.filter { it !in found && on(it).any(found::contains) }
      found += more
    } while (more.isNotEmpty())
    return found
  }

  /** What the project's plugin builds on, directly or not. */
  private val foundations by lazy { closure(project, ::buildsOn) }

  /** Whoever has to wait because of the project's plugin alone, those included that cannot. */
  private val related by lazy { withFollowers(foundations, ::buildsOn) }

  /** Whoever does not, and is to wait nevertheless, as somebody wants their data kept. */
  private val added by lazy { project?.keepData.orEmpty().mapNotNull(::find) - related }

  private val unableWithout by lazy { withFollowers(setOfNotNull(project), ::dependsOn) }

  private val followers by lazy {
    unableWithout + (withFollowers(setOfNotNull(project), ::buildsOn) - foundations)
  }

  /**
   * The names of those whose data is kept, and who therefore start late: what the project's plugin
   * builds on, and whoever builds on that or on the plugin itself, and the same of those [added].
   * Not those that a running server [cannot load][canWait], nor what these need, nor whoever never
   * starts because of them.
   */
  fun waiting(canWait: (PluginDescriptor) -> Boolean): Set<String> {
    val stuck = unableWithout.filter { it in all && !canWait(it) }.toSet()
    val neverStart = withFollowers(stuck, ::dependsOn)
    val wanted = related + added.flatMap { closure(it, ::buildsOn) }
    val left =
        withFollowers(wanted, ::buildsOn).filterTo(mutableSetOf()) {
          it in all && canWait(it) && it !in neverStart
        }
    do {
      // Paper does not even load one that cannot do without the project's, whoever else needs it.
      val needed = (all - left - unableWithout).flatMap(::needs).toSet() - unableWithout
    } while (left.removeAll(needed))
    return left.map { it.name }.toSet()
  }

  /**
   * What each plugin that has to do with the project's has to do with it, for the user: the one
   * between the two, over as few others as there can be, and which of them builds on the other. Of
   * those [added] it is `keep_data`.
   */
  fun reasons(): Map<String, String> {
    val reasons = added.associateTo(mutableMapOf()) { it.name to "keep_data in propel.toml" }
    var reached = listOfNotNull(project) + added
    while (reached.isNotEmpty()) {
      reached = reached.flatMap { at ->
        fun new(found: List<PluginDescriptor>, reason: String) = found.filter {
          it != project && reasons.putIfAbsent(it.name, reason) == null
        }
        new(buildsOn(at), "${at.name} builds on it") +
            new(all.filter { at in buildsOn(it) }, "builds on ${at.name}")
      }
    }
    return reasons
  }

  /** What [plugin] cannot start without, or would start differently. */
  private fun needs(plugin: PluginDescriptor): List<PluginDescriptor> =
      // One with an early start is enabled before all others. At best it finds them loaded and not
      // yet enabled, so only a missing `depend` makes a difference to it.
      if (plugin.startsEarly) dependsOn(plugin) else buildsOn(plugin)

  /** When [plugin] starts, as one that waits. */
  fun startOf(plugin: PluginDescriptor): LateStart =
      when {
        plugin in followers -> LateStart.AFTER_PLUGIN
        plugin.startsEarly -> LateStart.BEFORE_WORLD
        else -> LateStart.BEFORE_PLUGIN
      }

  /** Whether Paper does not load [plugin] where the project's is missing. */
  fun needsProject(plugin: PluginDescriptor): Boolean = plugin in unableWithout

  /**
   * Each after those it builds on, which is the order that those that wait are enabled in. Where
   * they do so in a circle, somebody has to be first, but never before its `depend`, which it
   * cannot do without.
   */
  fun inLoadOrder(): List<PluginDescriptor> {
    val ordered = mutableListOf<PluginDescriptor>()
    val underway = mutableSetOf<PluginDescriptor>()
    fun load(plugin: PluginDescriptor) {
      if (plugin !in all || plugin in ordered || !underway.add(plugin)) return
      dependsOn(plugin).forEach(::load)
      // One that cannot come before somebody who is underway gets its turn after that one.
      buildsOn(plugin)
          .filter { closure(it, ::dependsOn).none { needed -> needed != it && needed in underway } }
          .forEach(::load)
      ordered += plugin
      underway -= plugin
    }
    all.forEach(::load)
    return ordered
  }
}
