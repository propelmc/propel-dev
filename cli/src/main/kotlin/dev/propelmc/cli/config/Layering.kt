package dev.propelmc.cli.config

import dev.propelmc.cli.sync.SyncPaths

/**
 * Whether the project's base snapshot can be made in layers: from a server that knows nothing of
 * the project, which it gets once it runs.
 */
sealed interface Layering {
  class Layers(
      /** The server that Paper starts as. Every project with the same one shares it. */
      val server: PropelToml,
      /**
       * Who starts in [server] once before its snapshot, to download, as of a [PluginStart.Twice].
       */
      val downloading: List<PluginJar>,
      val devWorld: DevWorld,
      /** What is loaded into it before the project's snapshot is taken, in this order. */
      val staying: List<PluginJar>,
      /** What each server from that snapshot gets with the project's own plugin, in this order. */
      val waiting: List<WaitingJar>,
      /**
       * What the recipe copies into `plugins` for anybody but [waiting] and the project's plugin.
       */
      val files: List<FileCopy>,
      /** What it copies there for these, which each server gets with them ([mergedWith]). */
      val lateFiles: List<FileCopy>,
  ) : Layering

  /** [reason] is as of a [PluginStart.Twice]. Null when there is nothing to tell. */
  class Refused(val reason: String?) : Layering
}

/** Tells how [RecipeSynthesizer] makes the layers of a recipe. */
internal object LayerPlanner {
  /** Who goes where, or why the server has to start with all of them. */
  sealed interface Placement {
    class Placed(
        val staying: List<PluginJar>,
        val waiting: List<WaitingJar>,
        /** The recipe's files for `plugins`, by whom they are for. */
        val ofStaying: List<FileCopy>,
        val late: List<FileCopy>,
    ) : Placement

    class Refused(val reason: String) : Placement
  }

  /**
   * [recipe] without the project's own plugin, whose files are in the directory [ownPlugin] of
   * `plugins`. [start] is how its plugins start.
   */
  fun place(recipe: PropelToml, ownPlugin: String, start: PluginStart): Placement {
    val split =
        when (start) {
          is PluginStart.Once -> start.split
          is PluginStart.Twice ->
              start.split?.takeIf { start.downloading.isNotEmpty() }
                  ?: return Placement.Refused(start.reason)
        }
    (ofServer(recipe) ?: ofAny(split) ?: ofStaying(recipe, split.staying))?.let {
      return Placement.Refused(it)
    }
    val ofPlugins = recipe.files.filter { it.isIn("plugins") }
    val comesLate = split.waitingJars.map { it.descriptor.name } + ownPlugin
    val (late, ofStaying) =
        ofPlugins.partition { file -> comesLate.any { file.isIn("plugins/$it") } }
    return Placement.Placed(
        staying = PluginClassifier.inLoadOrder(split.staying.map(::whenRunning)),
        waiting = split.waiting,
        ofStaying = ofStaying,
        late = late,
    )
  }

  /**
   * Why there is no layer 0 for [recipe], as far as it tells by itself. Its plugins may still have
   * something against layers.
   */
  fun problemOf(recipe: PropelToml): String? =
      if (!ModeSelection.runsCompanion(recipe.server)) {
        "${recipe.server.software} cannot load a plugin late"
      } else PluginStarts.neededBy(recipe) ?: ofServer(recipe)

  /**
   * What goes into layer 0 of what [recipe] copies. A plugin that is [downloading] has its files
   * there, as they may say what it needs.
   */
  fun filesOfServer(recipe: PropelToml, downloading: List<PluginJar>): List<FileCopy> =
      recipe.files
          .filter { file ->
            !file.isIn("plugins") || downloading.any { file.isIn("plugins/${it.descriptor.name}") }
          }
          .sortedBy { it.dest }

  /** Why [recipe] describes no server that other projects could have as well. */
  private fun ofServer(recipe: PropelToml): String? =
      when {
        recipe.server.source !is ServerSource.Managed -> "the server's jar is the project's own"
        recipe.snapshot.layers == false -> "propel.toml wants no layers (snapshot.layers)"
        recipe.snapshot.saysHowToStart -> "[snapshot] in propel.toml says how the server starts"
        recipe.files.any { it.isIn("plugins/update") } ->
            "only a starting server takes what is in plugins/update/"
        // Such as an agent. The JVM would not even start without it.
        recipe.java.args.any { "plugins/" in it } ->
            "[java] args name a file in plugins/, which is not there yet as the server starts"
        else -> null
      }

  /** Each jar goes to the server under its own name, and is a path there (see [SyncPaths]). */
  private fun ofAny(split: PluginSplit): String? =
      (split.staying + split.waitingJars)
          .find { !SyncPaths.isName(it.fileName) }
          ?.let { "the name of ${it.fileName} does not work on every system" }

  /** The plugins may need what the project does before its snapshot. */
  private val SnapshotSpec.saysHowToStart: Boolean
    get() =
        warmup.isNotEmpty() ||
            ready != null ||
            settle.let { it != null && it.millis > 0 } ||
            prep == true

  /** Why a server that has started cannot load one of the plugins [staying] in it. */
  private fun ofStaying(recipe: PropelToml, staying: List<PluginJar>): String? {
    if (staying.isEmpty()) return null
    return staying
        .find { it.descriptor.whenRunning == null }
        ?.let { "only a starting server can load ${it.fileName}" }
        ?: AFTER_PLUGINS.firstOrNull { file -> recipe.files.any { it.path == file } }
            ?.let { "the server reads $it only once, after it has its plugins" }
  }

  private fun whenRunning(plugin: PluginJar) =
      PluginJar(
          plugin.source,
          plugin.fileName,
          plugin.file,
          checkNotNull(plugin.descriptor.whenRunning),
      )

  /**
   * What they say about a plugin is lost, or wins over the plugin's own word, where it comes later.
   * Not so `commands.yml`, whose aliases the companion registers again.
   */
  private val AFTER_PLUGINS = listOf("permissions.yml", "help.yml")
}
