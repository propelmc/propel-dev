package dev.propelmc.cli.config

/**
 * Whether the project's base snapshot can be made in layers: from a server that knows nothing of
 * the project, which it gets once it runs.
 */
sealed interface Layering {
  class Layers(
      /** The server that Paper starts as. Every project with the same one shares it. */
      val server: PropelToml,
      val devWorld: DevWorld,
      /** What is loaded into it before the project's snapshot is taken, in this order. */
      val staying: List<PluginJar>,
      /** What each server from that snapshot gets with the project's own plugin, in this order. */
      val waiting: List<PluginJar>,
      /**
       * What the recipe copies into `plugins` for anybody but [waiting] and the project's plugin.
       * Their files come with them.
       */
      val files: List<FileCopy>,
  ) : Layering

  /** [reason] is for the user. Null when there is nothing to tell. */
  class Refused(val reason: String?) : Layering
}

/** Tells how [RecipeSynthesizer] makes the layers of a recipe. */
internal object LayerPlanner {
  /** Who goes where, or why the server has to start with all of them. */
  sealed interface Placement {
    class Placed(
        val staying: List<PluginJar>,
        val waiting: List<PluginJar>,
        /** The recipe's files by where they go: into the bare server, or after it. */
        val ofServer: List<FileCopy>,
        val ofPlugins: List<FileCopy>,
    ) : Placement

    class Refused(val reason: String) : Placement
  }

  /**
   * [recipe] without the project's own plugin, whose files are in the directory [ownPlugin] of
   * `plugins`. [start] is how its plugins start.
   */
  fun place(recipe: PropelToml, ownPlugin: String, start: PluginStart): Placement {
    if (start is PluginStart.Twice) return Placement.Refused(start.reason)
    val split = (start as PluginStart.Once).split
    (ofServer(recipe) ?: ofStaying(recipe, split.staying))?.let {
      return Placement.Refused(it)
    }
    val (ofPlugins, ofServer) = recipe.files.partition { it.isIn("plugins") }
    val late = split.waiting.map { it.descriptor.name } + ownPlugin
    return Placement.Placed(
        staying = PluginClassifier.inLoadOrder(split.staying.map(::whenRunning)),
        waiting = split.waiting,
        ofServer = ofServer,
        ofPlugins = ofPlugins.filterNot { file -> late.any { file.isIn("plugins/$it") } },
    )
  }

  /** Why [recipe] describes no server that other projects could have as well. */
  private fun ofServer(recipe: PropelToml): String? =
      when {
        recipe.server.source !is ServerSource.Managed -> "the server's jar is the project's own"
        recipe.snapshot.saysHowToStart -> "[snapshot] in propel.toml says how the server starts"
        recipe.files.any { it.isIn("plugins/update") } ->
            "only a starting server takes what is in plugins/update/"
        else -> null
      }

  /** The plugins may need what the project does before its snapshot. */
  private val SnapshotSpec.saysHowToStart: Boolean
    get() =
        warmup.isNotEmpty() ||
            ready != null ||
            settle.let { it != null && it.millis > 0 } ||
            prep == true

  /** Why a server that has started cannot load one of the plugins [staying] in it. */
  private fun ofStaying(recipe: PropelToml, staying: List<PluginJar>): String? {
    // By its paper-plugin.yml, Paper would know that there is nothing to translate.
    val misread = staying.filter { it.descriptor.isPaperPlugin && !it.descriptor.isMojangMapped }
    val downloading = staying.filter { it.descriptor.whenRunning?.downloads == true }
    return staying
        .find { it.descriptor.whenRunning == null }
        ?.let { "only a starting server can load ${it.fileName}" }
        ?: misread
            .firstOrNull { PluginStarts.translates(recipe.server) }
            ?.let { "Paper would translate ${it.fileName} once the server runs" }
        ?: downloading
            .firstOrNull { PluginStarts.lacksNetwork(recipe) }
            ?.let(PluginStarts::downloading)
  }

  private fun whenRunning(plugin: PluginJar) =
      PluginJar(
          plugin.source,
          plugin.fileName,
          plugin.file,
          checkNotNull(plugin.descriptor.whenRunning),
      )

  private fun FileCopy.isIn(directory: String) =
      RecipePaths.normalize(dest).orEmpty().startsWith("$directory/")
}
