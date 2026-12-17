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
 * - there the plugins that the project's builds on do not run in the snapshot either: they wait for
 *   their data from the last server. Where [PluginClassifier] can tell which those are, the recipe
 *   has them waiting from the start, and the server starts only once. Otherwise it starts twice,
 *   and the companion sets them aside in between;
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
    val buildsOnSome = metadata.buildsOn.isNotEmpty()
    val split = (starts.of(others, metadata) as? PluginStart.Once)?.split
    // The companion needs the list even when nobody is on it. Without one, it would take the
    // plugins that do run for what has to wait.
    val waiting = split?.waiting?.takeIf { buildsOnSome }
    val placed =
        when {
          split != null -> startOnce(others, waiting)
          buildsOnSome -> haveDependenciesWait(others)
          else -> others // Propel gives the plugins a first start with the network.
        }
    val someWait = if (split != null) split.waiting.isNotEmpty() else buildsOnSome
    val base = useVoidWorld(lean(placed), isMissingSome = strippedOwn || someWait)
    return SynthesizedRecipe(
        checked(addCompanion(base, recordedBy(metadata))),
        devWorld(recipe),
        waiting,
    )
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
    return when (val placement = LayerPlanner.place(others, metadata.pluginName, start)) {
      is LayerPlanner.Placement.Refused -> Layering.Refused(placement.reason)
      is LayerPlanner.Placement.Placed ->
          Layering.Layers(
              server = layerZero(recipe),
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
   */
  fun layerZero(recipe: PropelToml): PropelToml {
    val bare =
        recipe.copy(
            name = null,
            plugins = emptyList(),
            files = LayerPlanner.filesOfServer(recipe),
        )
    val base = useVoidWorld(lean(startOnce(bare, waiting = null)), isMissingSome = false)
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
    // A heap was chosen for a server of the size that Propel gives it, and may not fit this one.
    val saysHowMuch = vm.memoryMib != null || recipe.java.heap != null
    val memoryMib = if (saysHowMuch) vm.memoryMib else checkedMemory()
    return recipe.copy(
        vm = vm.copy(vcpus = vm.vcpus ?: tuning.vcpus, memoryMib = memoryMib),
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

  /** Has the server start once, with [waiting] and their list, if any, already in their place. */
  private fun startOnce(recipe: PropelToml, waiting: List<PluginJar>?): PropelToml {
    val once = recipe.copy(snapshot = recipe.snapshot.copy(bake = false))
    if (waiting == null) return once
    val staying =
        recipe.plugins.flatMap { source ->
          val brought = jars.pluginsOf(source).orEmpty()
          val kept = brought.filter { jar -> waiting.none { it.source == jar.source } }
          if (kept.size == brought.size) listOf(source) else kept.map { it.source }
        }
    val setAside = waiting.map { FileCopy(sourceOf(it), "$WAITING_DIR/${it.fileName}") }
    val list = FileCopy(WAITING_LIST, "$WAITING_DIR/$WAITING_LIST_NAME")
    return once.copy(plugins = staying, files = recipe.files + setAside + list)
  }

  /**
   * The companion sets them aside as the server's first start ends. With network access Propel
   * would otherwise make do with the one start that the snapshot is of.
   */
  private fun haveDependenciesWait(recipe: PropelToml): PropelToml =
      recipe.copy(
          java = recipe.java.copy(args = recipe.java.args + "-D$WAIT_PROPERTY=true"),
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
    // own plugin, or of one it builds on. Neither runs while the base boots.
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
     * start with it, nor with `bake = true`, which asks for a first start for whatever reason.
     * There they only tell whether one is the project's own.
     */
    fun dependsOnJars(recipe: PropelToml, selection: ModeSelection): Boolean =
        selection.mode == ReloadMode.DYNAMIC && !PluginStarts.asksForFirstStart(recipe)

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

    private const val WAITING_SOURCE = ".propel/session/waiting"
    private const val WAITING_LIST_NAME = "plugins.json"

    /** And where it says their list is. */
    const val WAITING_LIST = "$WAITING_SOURCE/$WAITING_LIST_NAME"

    /**
     * Where they are in the server directory, with the list. Mirror of the companion's
     * `Dependencies.DIRECTORY`, as [WAITING_LIST_NAME] is of its `Dependencies.LIST`.
     */
    const val WAITING_DIR = ".propel-dev/waiting"

    /** In the server directory. `.propel-dev`, as Propel keeps `.propel` for itself. */
    const val AGENT_DEST = ".propel-dev/propel-dev-agent.jar"

    /**
     * Tells the companion to keep the plugins that the project's builds on waiting. Mirror of its
     * `Dependencies.WAIT_PROPERTY`.
     */
    const val WAIT_PROPERTY = "propel-dev.dependencies-wait"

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
     * list of them all as [RecipeSynthesizer.WAITING_LIST], which may be empty. Null when there is
     * to be none.
     */
    val waiting: List<PluginJar>? = null,
)

/** The world the developer plays in, which the session keeps in `.propel/dev-world/`. */
data class DevWorld(
    val name: String,
    /** `[world] path`: what a new dev world starts as, or null to generate one. */
    val seedPath: String?,
    /** The recipe's own `server.properties` about world generation. */
    val generation: Map<String, Any>,
)
