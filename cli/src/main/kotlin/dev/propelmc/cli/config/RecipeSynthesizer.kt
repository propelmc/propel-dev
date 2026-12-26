package dev.propelmc.cli.config

import dev.propelmc.cli.gradle.ProjectMetadata

/**
 * Turns the project's recipe into the one a dev session builds its base snapshot from. Pure: the
 * project's `propel.toml` is never touched, and everything in it that the session does not need to
 * change is carried over as it is.
 *
 * What changes:
 * - the project's own plugin is taken out, wherever the recipe names it, because the companion
 *   loads it later ([ReloadMode.DYNAMIC]), or replaced by its current jar ([ReloadMode.NATIVE]);
 * - the companion, the agent and the companion's port are added, where the server can run them;
 * - in [ReloadMode.DYNAMIC] the server's default world becomes an empty one nobody visits, since
 *   the default world is the one world Paper cannot unload. The world the recipe describes becomes
 *   the [DevWorld], which the companion loads beside it;
 * - there the plugins that the project's builds on, and those that build on it, do not run in the
 *   snapshot either: they wait for their data from the last server. Where [PluginClassifier] can
 *   tell which those are, the recipe has them waiting from the start, and the server starts only
 *   once. Otherwise it starts twice, and the companion sets them aside in between;
 * - and there [SnapshotTuning] fills in what the recipe leaves open.
 */
class RecipeSynthesizer(
    private val jars: LocalJars,
    private val tuning: SnapshotTuning,
) {
  private val starts = PluginStarts(jars)

  fun synthesize(
      recipe: PropelToml,
      metadata: ProjectMetadata,
      selection: ModeSelection,
  ): SynthesizedRecipe {
    if (selection.mode == ReloadMode.NATIVE) {
      val (withPlugin) = placePlugin(recipe, metadata, bake = true)
      val native =
          if (selection.instant) addCompanion(withPlugin, recordedBy(metadata)) else withPlugin
      return SynthesizedRecipe(checked(native), devWorld = null)
    }
    val (others, strippedOwn) = placePlugin(recipe, metadata, bake = false)
    val start = starts.of(others, metadata)
    val waiting = (start as? PluginStart.Once)?.split?.waiting
    val placed = if (waiting != null) startOnce(others, waiting) else startTwice(others)
    val allRun = start.split?.let { it.waiting.isEmpty() && it.neverStart.isEmpty() } == true
    val base = useVoidWorld(lean(placed), isMissingSome = strippedOwn || !allRun)
    return SynthesizedRecipe(
        checked(addCompanion(base, recordedBy(metadata))),
        devWorld(recipe),
        waiting,
    )
  }

  /**
   * Which of the plugins of [recipe] wait in dynamic mode, or null where the jars do not tell. The
   * server may still know better.
   */
  internal fun split(recipe: PropelToml, metadata: ProjectMetadata): PluginSplit? {
    val (others) = placePlugin(recipe, metadata, bake = false)
    return starts.split(others, metadata)
  }

  /**
   * The same server in layers, where that comes to the same: one for every project whose server is
   * like this one's, and what a running one takes to become the project's.
   */
  fun layers(
      recipe: PropelToml,
      metadata: ProjectMetadata,
      selection: ModeSelection,
  ): Layering {
    if (selection.mode == ReloadMode.NATIVE) return Layering.Refused(reason = null)
    val (others) = placePlugin(recipe, metadata, bake = false)
    val start = starts.of(others, metadata)
    val downloading = (start as? PluginStart.Twice)?.downloading.orEmpty()
    return when (val placement = LayerPlanner.place(others, metadata.pluginName, start)) {
      is LayerPlanner.Placement.Refused -> Layering.Refused(placement.reason)
      is LayerPlanner.Placement.Placed ->
          Layering.Layers(
              server = layerZero(recipe, downloading),
              downloading = downloading,
              devWorld = devWorld(recipe),
              staying = placement.staying,
              waiting = placement.waiting,
              files = placement.ofStaying,
              lateFiles = placement.late,
          )
    }
  }

  /**
   * The server of [recipe] alone, where [LayerPlanner] has nothing against it. It is made of
   * nothing that is the project's own, and written in one way only, so that two projects ask for
   * the same, and so does whoever has it made before there is a project. The companion tells the
   * agent what to record.
   *
   * Those that are [downloading] do so at a first start, as only that one has a network. Then the
   * companion takes them out, by the [DOWNLOADING] list. What they made stays, for when they are
   * loaded like the others.
   */
  fun layerZero(recipe: PropelToml, downloading: List<PluginJar> = emptyList()): PropelToml {
    val list = FileCopy(DOWNLOADING, "$WAITING_DIR/$DOWNLOADING_NAME")
    val bare =
        recipe.copy(
            name = null,
            plugins = downloading.map { PluginSource.Path(downloadingFrom(it)) },
            files =
                LayerPlanner.filesOfServer(recipe, downloading) +
                    listOfNotNull(list.takeIf { downloading.isNotEmpty() }),
            snapshot = recipe.snapshot.copy(bake = downloading.isNotEmpty(), layers = null),
        )
    val base = useVoidWorld(lean(bare), isMissingSome = false)
    val sorted = base.server.copy(properties = base.server.properties.toSortedMap())
    return checked(addCompanion(base.copy(server = sorted), RECORD_LATER))
  }

  private fun checked(recipe: PropelToml): PropelToml {
    val problems = PropelTomlRules.problems(recipe)
    if (problems.isNotEmpty()) throw PropelTomlException(PropelToml.FILE_NAME, problems)
    return recipe
  }

  /** Fills in what [recipe] leaves open. */
  private fun lean(recipe: PropelToml): PropelToml {
    val vm = recipe.vm
    val snapshot = recipe.snapshot
    val memoryMib = if (SnapshotTuning.decidesMemoryOf(recipe)) checkedMemory() else vm.memoryMib
    return recipe.copy(
        vm = vm.copy(memoryMib = memoryMib),
        snapshot =
            snapshot.copy(
                settle = snapshot.settle ?: HumanDuration(0),
                prep = snapshot.prep ?: false,
                // Not warmup_join: without it, the first player after every reload waits for
                // seconds, for what the snapshot would have had ready.
            ),
    )
  }

  /** The size that [tuning] has. The user's own is held to Propel's rules under its own name. */
  private fun checkedMemory(): Long {
    val problem = PropelTomlRules.memoryProblem(SnapshotTuning.MEMORY, tuning.memoryMib)
    if (problem != null) throw PropelTomlException("The environment", listOf(problem))
    return tuning.memoryMib
  }

  // ── The other plugins ───────────────────────────────────────────────

  /**
   * Has the server start once, with [waiting] and their list already in their place. The companion
   * needs that list even when nobody is on it: a server with none has all plugins' data.
   */
  private fun startOnce(recipe: PropelToml, waiting: List<WaitingJar>): PropelToml {
    val staying =
        recipe.plugins.flatMap { source ->
          val brought = jars.pluginsOf(source).orEmpty()
          val kept = brought.filter { jar -> waiting.none { it.jar.source == jar.source } }
          if (kept.size == brought.size) listOf(source) else kept.map { it.source }
        }
    val setAside = waiting.map { FileCopy(sourceOf(it.jar), "$WAITING_DIR/${it.jar.fileName}") }
    val list = FileCopy(WAITING_LIST, "$WAITING_DIR/$WAITING_LIST_NAME")
    return recipe.copy(
        plugins = staying,
        files = recipe.files + setAside + list,
        snapshot = recipe.snapshot.copy(bake = false),
    )
  }

  /**
   * The companion sets them aside as the server's first start ends, and takes who they are from the
   * [PROJECT] file. With network access Propel would otherwise make do with the one start that the
   * snapshot is of.
   */
  private fun startTwice(recipe: PropelToml): PropelToml =
      recipe.copy(
          files = recipe.files + FileCopy(PROJECT, "$WAITING_DIR/$PROJECT_NAME"),
          snapshot = recipe.snapshot.copy(bake = true),
      )

  // ── The project's own plugin ────────────────────────────────────────

  private fun placePlugin(
      recipe: PropelToml,
      metadata: ProjectMetadata,
      bake: Boolean,
  ): Pair<PropelToml, Boolean> {
    val own = if (bake) listOf(PluginSource.Path(metadata.jarPath)) else emptyList()
    // Unnamed, so that a dev snapshot never takes the name the project's own builds go by.
    val unnamed = recipe.copy(name = null)
    return if (recipe.server.software == ServerSpec.FABRIC) {
      val (kept, stripped) = others(recipe.mods, metadata)
      unnamed.copy(mods = kept + own) to stripped
    } else {
      val (kept, stripped) = others(recipe.plugins, metadata)
      unnamed.copy(plugins = kept + own) to stripped
    }
  }

  /**
   * [sources] without the project's own plugin, plus whether anything was removed. A directory that
   * holds it is replaced by the other jars in it: naming the directory would bring the plugin back.
   */
  private fun others(
      sources: List<PluginSource>,
      metadata: ProjectMetadata,
  ): Pair<List<PluginSource>, Boolean> {
    var stripped = false
    val kept = sources.flatMap { source ->
      if (source !is PluginSource.Path) {
        val brought = jars.pluginsOf(source).orEmpty()
        if (brought.none { metadata.isCalled(it.descriptor.name) }) return@flatMap listOf(source)
        stripped = true
        return@flatMap emptyList()
      }
      val inDirectory = jars.inDirectory(source.path)
      val candidates = inDirectory ?: listOf(source.path)
      val others = candidates.filterNot { jars.isOwnPlugin(it, metadata) }
      when {
        others.size == candidates.size -> listOf(source)
        else -> {
          stripped = true
          others.map(PluginSource::Path)
        }
      }
    }
    return kept to stripped
  }

  // ── Companion and agent ─────────────────────────────────────────────

  private fun recordedBy(metadata: ProjectMetadata) = metadata.recordedPackages.joinToString(",")

  /** [recorded] is the agent's argument: packages, none for every class, or [RECORD_LATER]. */
  private fun addCompanion(recipe: PropelToml, recorded: String): PropelToml {
    if (COMPANION_PORT in recipe.network.ports) {
      throw PropelTomlException(
          PropelToml.FILE_NAME,
          listOf(
              "network.ports: $COMPANION_PORT is reserved for the Propel Dev companion; " +
                  "pick another port"
          ),
      )
    }
    if (recipe.network.ports.size == PropelTomlRules.MAX_EXTRA_PORTS) {
      throw PropelTomlException(
          PropelToml.FILE_NAME,
          listOf(
              "network.ports: at most ${PropelTomlRules.MAX_EXTRA_PORTS - 1} extra ports, " +
                  "as the Propel Dev companion takes one"
          ),
      )
    }
    val agentArg =
        "-javaagent:$GUEST_SERVER_DIR/$AGENT_DEST" + (if (recorded.isEmpty()) "" else "=$recorded")
    return recipe.copy(
        plugins = recipe.plugins + PluginSource.Path(COMPANION_JAR),
        files = recipe.files + FileCopy(AGENT_JAR, AGENT_DEST),
        java = recipe.java.copy(args = recipe.java.args + agentArg),
        network = recipe.network.copy(ports = recipe.network.ports + COMPANION_PORT),
    )
  }

  // ── Worlds ──────────────────────────────────────────────────────────

  /** [isMissingSome]: whether the recipe names plugins that do not run in the snapshot. */
  private fun useVoidWorld(recipe: PropelToml, isMissingSome: Boolean): PropelToml {
    val warmup =
        Warmup(WARMUP_COMMAND, expect = WARMUP_EXPECT, timeout = HumanDuration(WARMUP_TIMEOUT_MS))
            .takeIf { tuning.warmupWorld }
    // The ready log line and the expects of a shared CI recipe may wait on output of the project's
    // own plugin, of one that waits or of one that never starts. Neither runs while the base boots.
    val existingWarmup =
        if (isMissingSome) recipe.snapshot.warmup.map { it.copy(expect = null) }
        else recipe.snapshot.warmup
    val ready = if (isMissingSome) null else recipe.snapshot.ready
    return recipe.copy(
        server =
            recipe.server.copy(
                properties = OTHER_DIMENSIONS + recipe.server.properties + VOID_WORLD_PROPERTIES
            ),
        world = null,
        snapshot =
            recipe.snapshot.copy(ready = ready, warmup = existingWarmup + listOfNotNull(warmup)),
    )
  }

  companion object {
    /**
     * Whether it depends on the plugins' jars how the server starts. Not natively, where they all
     * start with it. With `bake = true` the companion finds out who waits, and the jars only tell
     * whether what the recipe waits for can come. Otherwise all they say is which one is the
     * project's own.
     */
    fun dependsOnJars(recipe: PropelToml, selection: ModeSelection): Boolean {
      val snapshot = recipe.snapshot
      val waitsForOutput = snapshot.ready != null || snapshot.warmup.any { it.expect != null }
      return selection.mode == ReloadMode.DYNAMIC && (snapshot.bake != true || waitsForOutput)
    }

    /** The world that [recipe] describes, as the session keeps it between servers. */
    fun devWorld(recipe: PropelToml): DevWorld =
        DevWorld(
            name = recipe.levelName,
            seedPath = recipe.world,
            generation = recipe.server.properties.filterKeys { it in GENERATION_KEYS },
        )

    /** The port the companion listens on in the guest. Mirror of its `DEFAULT_PORT`. */
    const val COMPANION_PORT = 7173L

    /**
     * Where the recipe says the companion and the agent are. Nothing is written there: both are
     * uploaded as blobs, and the request maps these paths to their digests.
     */
    const val COMPANION_JAR = ".propel/session/propel-dev-companion.jar"
    const val AGENT_JAR = ".propel/session/propel-dev-agent.jar"

    /**
     * Where the recipe says the jar of a [plugin] is that has to wait: in the project if it is the
     * project's, or else where nothing is written, as for [COMPANION_JAR].
     */
    fun sourceOf(plugin: PluginJar): String =
        when (val source = plugin.source) {
          is PluginSource.Path -> source.path
          is PluginSource.Remote -> "$WAITING_SOURCE/${plugin.fileName}"
        }

    /**
     * And where it says the jar of a [plugin] is that is only there to download: the same for every
     * project, wherever each has it from.
     */
    fun downloadingFrom(plugin: PluginJar): String = "$WAITING_SOURCE/${plugin.fileName}"

    private const val WAITING_SOURCE = ".propel/session/waiting"
    private const val WAITING_LIST_NAME = "plugins.json"
    private const val PROJECT_NAME = "project.json"
    private const val DOWNLOADING_NAME = "downloading.json"

    /** And where it says their list is. */
    const val WAITING_LIST = "$WAITING_SOURCE/$WAITING_LIST_NAME"

    /** And where it says that the project's plugin is described, which the companion goes by. */
    const val PROJECT = "$WAITING_SOURCE/$PROJECT_NAME"

    /** And where it says the list is of the jars that are only there to download. */
    const val DOWNLOADING = "$WAITING_SOURCE/$DOWNLOADING_NAME"

    /**
     * Where they are in the server directory, with the list. Mirror of the companion's
     * `Dependencies.DIRECTORY`, as the names of the other three files are of its `LIST`, `PROJECT`
     * and `DOWNLOADING`.
     */
    const val WAITING_DIR = ".propel-dev/waiting"

    /** In the server directory. `.propel-dev`, as Propel keeps `.propel` for itself. */
    const val AGENT_DEST = ".propel-dev/propel-dev-agent.jar"

    /**
     * The agent's argument where nobody knows the project yet: it records nothing until the
     * companion says what. Mirror of the agent's `RECORD_LATER`, and no package's name.
     */
    const val RECORD_LATER = "-"

    /** The server's directory in the guest. */
    const val GUEST_SERVER_DIR = "/srv/server"

    const val VOID_WORLD = "_propel_void"

    /**
     * The default world's nether and end are the dev world's as well. A random seed would be
     * another one in every base snapshot, and the chunks of one server would not fit those of the
     * next.
     */
    private val OTHER_DIMENSIONS: Map<String, Any> = mapOf("level-seed" to "propel-dev")

    /** Nothing to generate, light or save: the default world costs as little as Paper allows. */
    private val VOID_WORLD_PROPERTIES: Map<String, Any> =
        mapOf(
            PropelToml.LEVEL_NAME to VOID_WORLD,
            "level-type" to "minecraft:flat",
            // Not by way of generate-structures, which the nether and the end go by too.
            "generator-settings" to
                """{"layers":[],"biome":"minecraft:the_void","structure_overrides":[]}""",
        )

    /** What decides how a new world is generated, and so belongs to the dev world. */
    private val GENERATION_KEYS =
        setOf("level-seed", "level-type", "generator-settings", "generate-structures")

    /**
     * Compiles the world-loading path before the snapshot, where [SnapshotTuning] wants it. The
     * companion prints one of the two lines, and a failed warmup only means a slower first reload,
     * so either is enough.
     */
    const val WARMUP_COMMAND = "propeldev warmup-world"
    const val WARMUP_EXPECT = "World warmup (done|failed)"
    private const val WARMUP_TIMEOUT_MS = 30_000L
  }
}

/** [recipe] builds the base snapshot. [devWorld] is null when the server has its own world. */
data class SynthesizedRecipe(
    val recipe: PropelToml,
    val devWorld: DevWorld?,
    /**
     * The plugins that [recipe] has waiting, in the order to start them in. Whoever builds it has
     * to provide the jars that are not the project's, under [RecipeSynthesizer.sourceOf], and a
     * list of them all as [RecipeSynthesizer.WAITING_LIST], which may be empty. Null when the
     * server finds out who they are, for which it takes [RecipeSynthesizer.PROJECT], and in native
     * mode, where nobody waits.
     */
    val waiting: List<WaitingJar>? = null,
)

/** The world the developer plays in, which the session keeps in `.propel/dev-world/`. */
data class DevWorld(
    val name: String,
    /** `[world] path`: what a new dev world starts as, or null to generate one. */
    val seedPath: String?,
    /** The recipe's own `server.properties` about world generation. */
    val generation: Map<String, Any>,
)
