package dev.propelmc.cli.session

import dev.propelmc.cli.config.PluginDescriptor
import dev.propelmc.cli.config.PluginGraph
import dev.propelmc.cli.config.PluginSplit
import dev.propelmc.cli.gradle.ProjectMetadata
import dev.propelmc.cli.ipc.NotRunning
import dev.propelmc.cli.server.BaseSnapshot
import dev.propelmc.cli.ui.TerminalUI
import dev.propelmc.cli.watch.FileWatcher
import java.io.File
import java.nio.file.Path

/**
 * Says what the server's other plugins go without in dynamic mode, and what to do about it.
 * [splitOf] tells who would wait with a plan if the project's plugin were another, or null where
 * nobody can tell from here. That takes a look at every jar. [logOf] has all that the server with
 * an id has logged, also before its snapshot was taken.
 */
internal class PluginNotices(
    private val ui: TerminalUI,
    private val splitOf: (Plan, ProjectMetadata) -> PluginSplit?,
    private val logOf: (id: String) -> List<String>,
) {
  private enum class Notice {
    NEVER_STARTS,
    KEPT_FROM_NOW,
    KEPT_IF_ASKED,
    KEPT_NATIVELY,
    FILES_FROM_SNAPSHOT,
    NOT_THERE,
    CANNOT_WAIT,
    NEEDS_NO_ASKING,
  }

  /** Who was told of, which happens once in a session. */
  private val told = mutableSetOf<Pair<Notice, String>>()

  /** What [neverStart] last looked at. The same again has the same answer. */
  private var lastStarted: Pair<String, PluginDescriptor>? = null
  private var lastMissing: List<String> = emptyList()

  /** Who was off in the last server without an error, and has been told of. */
  private val silent = mutableSetOf<String>()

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
   * The first snapshot without the files [leftOut] is about to be made, as some have [changed]: a
   * wait that comes once, and looks like one that comes each time.
   */
  fun onlyOnce(projectDir: File, leftOut: List<Path>, changed: Set<String>) {
    val names = leftOut.map { FileWatcher.pathOf(it.toFile()) }.filter(changed::contains).toSet()
    if (names.isEmpty()) return
    val them = if (names.size == 1) "it" else "them"
    ui.status(
        "This takes longer, but only this once: the new snapshot is made without " +
            "${shownPaths(projectDir, names)}, and later changes to $them need none"
    )
  }

  /**
   * The recipe has changed, or one of its files: whoever is off now may be so for another reason.
   */
  fun serverChanged() = silent.clear()

  /**
   * The server [id] from [base] has started with [plan], and says that it does not run [others].
   */
  fun started(id: String, plan: Plan, base: BaseSnapshot, others: List<NotRunning>) {
    val missing = neverStart(plan, base)
    tell(Notice.NEVER_STARTS, missing) {
      "Not loaded: $it. That takes ${plan.metadata.pluginName} to be there as the server starts, " +
          "which it only is with --mode native"
    }
    sayWhy(id, others.filter { it.name !in missing })
  }

  /**
   * Names [plugins] with the error that is the reason. It may be nowhere in the terminal: the
   * session shows a log from the snapshot on, and many of them fail before that.
   *
   * Nobody is to take the server for one that runs them all, so this is said of every server. But a
   * plugin that turns itself off means to, and is no news the second time.
   */
  private fun sayWhy(id: String, plugins: List<NotRunning>) {
    val errors = errorsOf(id, plugins)
    for (plugin in plugins) {
      val error = errors[plugin]
      when {
        error != null -> ui.warning("Not running: ${plugin.name} ($error)")
        plugin.jar != null -> ui.warning("Not running: ${plugin.name} (not loaded, $NO_ERROR)")
        silent.add(plugin.name) -> ui.warning("Not running: ${plugin.name} (turned off, $NO_ERROR)")
      }
    }
    silent.retainAll(plugins.filter { it !in errors }.map { it.name }.toSet())
  }

  private fun errorsOf(id: String, plugins: List<NotRunning>): Map<NotRunning, String> {
    if (plugins.isEmpty()) return emptyMap()
    fun look(): Map<NotRunning, String> {
      val errors = LoggedErrors(logOf(id))
      return plugins.mapNotNull { plugin -> errors.of(plugin)?.let { plugin to it } }.toMap()
    }
    return lookTwice(::look) { errors -> plugins.all { it in errors || it.name in silent } }
  }

  /** A server writes its log beside its work, so the last lines may have been on their way. */
  private fun <T> lookTwice(look: () -> T, isEnough: (T) -> Boolean): T {
    val first = look()
    if (isEnough(first)) return first
    Thread.sleep(LOG_DELAY_MS)
    return look()
  }

  /**
   * Why the project's own plugin did not enable on the server [id], or null when its log does not
   * say. The server disables such a plugin, and has the exception nowhere else.
   */
  fun whyNotEnabled(id: String, plugin: ProjectMetadata): OwnError? {
    val own = NotRunning(plugin.pluginName)
    fun look(): OwnError? {
      val errors = LoggedErrors(logOf(id))
      return errors.of(own)?.let { OwnError(it, errors.placeOf(own, plugin.recordedPackages)) }
    }
    return lookTwice(::look) { it != null }
  }

  /** An error of the project's plugin, and the [place] in its code, if it was there. */
  class OwnError(val error: String, val place: String?)

  /**
   * The plugins that start over with the project's on every fresh server of [plan], with why and in
   * the order in which they do. Null without any, and where only the server can tell.
   */
  fun startingWith(plan: Plan): String? {
    if (plan.isNative) return null
    val waiting = splitOf(plan, plan.metadata)?.waiting.orEmpty().sortedBy { it.start }
    return waiting.joinToString { "${it.jar.descriptor.name} (${it.reason})" }.ifEmpty { null }
  }

  /**
   * Whose data of [names] starts over with every fresh server of [plan], and what to do about it.
   * Null without any. Whoever hears of it before it is lost can still do something.
   */
  fun notKept(plan: Plan, names: List<String>): String? {
    if (plan.isNative || names.isEmpty()) return null
    val helped = helpedByAsking(plan, names.filterNot(namedBy(plan)::contains))
    val ways =
        listOf(
            helped to "to keep it, ${asking(plan, helped)}",
            names - helped.toSet() to "only --mode native keeps it",
        )
    return ways
        .filter { (whose, _) -> whose.isNotEmpty() }
        .joinToString { (whose, way) -> "${whose.joinToString()} ($way)" }
  }

  /**
   * What `keep_data` asks for and the server of [plan] cannot do, or does anyway. For one that has
   * started, as the jars that tell are here by then.
   */
  fun aboutKeepData(plan: Plan) {
    val asked = plan.metadata.keepData
    if (asked.isEmpty()) return
    if (plan.isNative) {
      if (!told.add(Notice.NEEDS_NO_ASKING to "")) return
      ui.status(
          if (plan.hasCompanion)
              "keep_data is not needed in native mode: it keeps all plugins' data"
          else "keep_data does nothing on ${plan.recipe.server.software}: no plugin's data is kept"
      )
      return
    }
    val split = splitOf(plan, plan.metadata) ?: return
    val others = (split.staying + split.waitingJars).map { it.descriptor }
    val graph = PluginGraph(others, plan.metadata.descriptor)
    val there = others.map { it.name }.sorted().joinToString(limit = MAX_NAMES)
    tell(Notice.NOT_THERE, asked.filter { graph.find(it) == null }) {
      "keep_data in propel.toml names $it: the server has no such plugin" +
          if (there.isEmpty()) "" else ". It has $there"
    }
    val staying = split.staying.map { it.descriptor.name }
    tell(Notice.CANNOT_WAIT, asked.mapNotNull { graph.find(it)?.name }.filter(staying::contains)) {
      "keep_data does not work for $it, which has to start with the server. " +
          "Only --mode native keeps that data"
    }
  }

  private fun neverStart(plan: Plan, base: BaseSnapshot): List<String> {
    if (plan.isNative) return emptyList()
    val now = base.snapshot.id to plan.metadata.descriptor
    if (now != lastStarted) {
      lastStarted = now
      lastMissing = splitOf(plan, plan.metadata)?.neverStart.orEmpty().map { it.descriptor.name }
    }
    return lastMissing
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
    val helped = helpedByAsking(next, unnamed)
    tell(Notice.KEPT_IF_ASKED, helped) {
      "What $it saved is lost: the next server does not have it. To keep it, " +
          "${asking(next, helped)}, or use --mode native"
    }
    // Where only the next server can tell, naming one may have been all it took.
    val stuck = if (split == null) named.filter(namedBy(was)::contains) else named
    tell(Notice.KEPT_NATIVELY, unnamed - helped.toSet() + stuck) {
      "What $it saved is lost: the next server does not have it. Only --mode native keeps it"
    }
  }

  /**
   * What these [names] in the server's directory have in them has changed, and they are from the
   * snapshot: whoever made them runs there already, or `propel.toml` has them.
   */
  fun lostFiles(names: List<String>) =
      tell(Notice.FILES_FROM_SNAPSHOT, names) {
        "What has changed in $it is lost: the next server has it as in the snapshot. With --mode " +
            "native it is kept, and also if it is from a plugin that you name in keep_data under " +
            "[dev] in propel.toml"
      }

  private fun tell(notice: Notice, plugins: List<String>, message: (String) -> String) {
    val news = plugins.filter { told.add(notice to it) }
    if (news.isNotEmpty()) ui.warning(message(news.joinToString()))
  }

  /** Who of [names] would wait if `keep_data` had them all. */
  private fun helpedByAsking(plan: Plan, names: List<String>): List<String> {
    if (names.isEmpty()) return emptyList()
    val plugin = plan.metadata.copy(keepData = plan.metadata.keepData + names)
    val waiting = splitOf(plan, plugin)?.waitingNames() ?: return names
    return names.filter(waiting::contains)
  }

  /** The line that keeps the data of [names], too. A second one would be wrong. */
  private fun asking(plan: Plan, names: List<String>): String {
    val asked = plan.metadata.keepData
    val list = (asked + names).joinToString { "\"$it\"" }
    return "${if (asked.isEmpty()) "add" else "set"} keep_data = [$list] under [dev] in propel.toml"
  }

  /** Whom the plugin of [plan] or `keep_data` names, in any case. */
  private fun namedBy(plan: Plan): Set<String> =
      plan.metadata
          .run { depend + softdepend + keepData }
          .toSortedSet(String.CASE_INSENSITIVE_ORDER)

  private fun PluginSplit.waitingNames(): List<String> = waitingJars.map { it.descriptor.name }

  private companion object {
    const val NO_ERROR = "without an error in the log"
    const val LOG_DELAY_MS = 300L
    const val MAX_NAMES = 10
  }
}
