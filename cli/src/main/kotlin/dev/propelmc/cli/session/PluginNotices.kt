package dev.propelmc.cli.session

import dev.propelmc.cli.config.PluginDescriptor
import dev.propelmc.cli.config.PluginSplit
import dev.propelmc.cli.gradle.ProjectMetadata
import dev.propelmc.cli.server.BaseSnapshot
import dev.propelmc.cli.ui.TerminalUI

/**
 * Says what the server's other plugins go without in dynamic mode, and what to do about it.
 * [splitOf] tells who would wait with a plan if the project's plugin were another, or null where
 * nobody can tell from here. That takes a look at every jar.
 */
internal class PluginNotices(
    private val ui: TerminalUI,
    private val splitOf: (Plan, ProjectMetadata) -> PluginSplit?,
) {
  private enum class Notice {
    NEVER_STARTS,
    KEPT_FROM_NOW,
    KEPT_IF_NAMED,
    KEPT_NATIVELY,
  }

  /** Who was told of, which happens once in a session. */
  private val told = mutableSetOf<Pair<Notice, String>>()

  /** What [started] last looked at. The same again has the same answer. */
  private var lastStarted: Pair<String, PluginDescriptor>? = null

  /** A snapshot was made for [plan], whose warmup commands only reach who is in it. */
  fun built(plan: Plan) {
    if (plan.isNative || plan.recipe.snapshot.warmup.isEmpty()) return
    val waiting = splitOf(plan, plan.metadata)?.waitingNames()
    if (waiting?.isEmpty() == true) return
    val whom = waiting?.joinToString() ?: "plugins that yours builds on, or that build on it,"
    ui.warning(
        "The warmup commands ran before $whom started. Do in the game what they were to set up there"
    )
  }

  /**
   * A server from [base] runs with [plan]. What Paper says of plugins that it did not load there is
   * in the snapshot's log only.
   */
  fun started(plan: Plan, base: BaseSnapshot) {
    val now = base.snapshot.id to plan.metadata.descriptor
    if (plan.isNative || now == lastStarted) return
    lastStarted = now
    val missing = splitOf(plan, plan.metadata)?.neverStart.orEmpty().map { it.descriptor.name }
    tell(Notice.NEVER_STARTS, missing) {
      "Not loaded: $it. That takes ${plan.metadata.pluginName} to be there as the server starts, " +
          "which it only is with --mode native"
    }
  }

  /**
   * The plugins [names] of a server for [was] have changed data that the next one, which is for
   * [next], does not get.
   */
  fun lost(names: List<String>, was: Plan, next: Plan) {
    if (names.isEmpty()) return
    val split = splitOf(next, next.metadata)
    val waiting = split?.waitingNames().orEmpty()
    val installed = split?.run { waiting + staying.map { it.descriptor.name } } ?: names
    val (kept, others) =
        names.filter(installed::contains).partition { next.isNative || it in waiting }
    tell(Notice.KEPT_FROM_NOW, kept) { "What $it saved until now is lost. From here on it is kept" }

    val (named, unnamed) = others.partition(namedBy(next)::contains)
    val helped = helpedByNaming(next, unnamed)
    tell(Notice.KEPT_IF_NAMED, helped) {
      "What $it saved is lost: the next server does not have it. To keep it, name $it in your " +
          "plugin's softdepend, or use --mode native"
    }
    // Where only the next server can tell, naming one may have been all it took.
    val stuck = if (split == null) named.filter(namedBy(was)::contains) else named
    tell(Notice.KEPT_NATIVELY, unnamed - helped.toSet() + stuck) {
      "What $it saved is lost: the next server does not have it. Only --mode native keeps it"
    }
  }

  private fun tell(notice: Notice, plugins: List<String>, message: (String) -> String) {
    val news = plugins.filter { told.add(notice to it) }
    if (news.isNotEmpty()) ui.warning(message(news.joinToString()))
  }

  /** Who of [names] would wait if the project's plugin named them all. */
  private fun helpedByNaming(plan: Plan, names: List<String>): List<String> {
    if (names.isEmpty()) return emptyList()
    val plugin = plan.metadata.copy(softdepend = plan.metadata.softdepend + names)
    val waiting = splitOf(plan, plugin)?.waitingNames() ?: return names
    return names.filter(waiting::contains)
  }

  /** Whom the plugin of [plan] names, in any case. */
  private fun namedBy(plan: Plan): Set<String> =
      plan.metadata.run { depend + softdepend }.toSortedSet(String.CASE_INSENSITIVE_ORDER)

  private fun PluginSplit.waitingNames(): List<String> = waitingJars.map { it.descriptor.name }
}
