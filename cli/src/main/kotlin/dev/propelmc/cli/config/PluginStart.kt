package dev.propelmc.cli.config

import dev.propelmc.cli.gradle.ProjectMetadata

/** What the plugins of a recipe need of the server that its snapshot is of. */
internal sealed interface PluginStart {
  /** Who waits, by what the jars say. Null where they do not tell, and some may. */
  val split: PluginSplit?

  /** Their jars tell everything: who of them starts with the server, and who has to wait. */
  class Once(override val split: PluginSplit) : PluginStart

  /**
   * The server has to start once before: to tell who they are, or to have one ready for its late
   * start. [reason] is for the user, and may have a second line on what to do about it.
   */
  class Twice(
      val reason: String,
      override val split: PluginSplit?,
      /**
       * Those that download what they need, and whoever they do not start without, by file name.
       * They can do so in a server that has nothing else of the project's. Empty where it takes the
       * project's own server.
       */
      val downloading: List<PluginJar> = emptyList(),
  ) : PluginStart
}

/** Reads from the jars how the plugins of a recipe start. */
internal class PluginStarts(private val jars: LocalJars) {

  /** [recipe] without the project's own plugin, which [metadata] is about. */
  fun of(recipe: PropelToml, metadata: ProjectMetadata): PluginStart {
    val split = split(recipe, metadata)
    neededBy(recipe)?.let {
      return PluginStart.Twice(it, split)
    }
    if (split == null) {
      return PluginStart.Twice("it takes a server to tell which plugins there are", split = null)
    }
    needsTranslation(recipe, split)?.let {
      return PluginStart.Twice(translating(it), split)
    }
    val all = split.staying + split.waitingJars
    val downloading = if (lacksNetwork(recipe)) all.filter(jars::downloads) else emptyList()
    return if (downloading.isEmpty()) PluginStart.Once(split)
    else {
      val reason = downloading(downloading.first(), isAnyLocal(all))
      PluginStart.Twice(reason, split, withNeeded(downloading, all, metadata.descriptor))
    }
  }

  /** Whether a plugin of [recipe] may have a first start, as its jar says or is not here to say. */
  fun mayDownload(recipe: PropelToml): Boolean =
      lacksNetwork(recipe) &&
          recipe.plugins.any { source -> jars.pluginsOf(source)?.any(jars::downloads) ?: true }

  /** Null where the jars do not tell. Not all of them may be here. */
  fun split(recipe: PropelToml, metadata: ProjectMetadata): PluginSplit? {
    if (bringsPluginAsFile(recipe)) return null
    val plugins = recipe.plugins.flatMap { jars.pluginsOf(it) ?: return null }
    return PluginClassifier.split(plugins, metadata.descriptor)
  }

  private fun needsTranslation(recipe: PropelToml, split: PluginSplit): PluginJar? =
      if (translates(recipe.server)) split.waitingJars.find { !it.descriptor.isMojangMapped }
      else null

  /**
   * [downloading], and whoever of [all] they do not start without. Nobody where that is the
   * [project]'s plugin or a file here, whose every change would take one more such start.
   */
  private fun withNeeded(
      downloading: List<PluginJar>,
      all: List<PluginJar>,
      project: PluginDescriptor,
  ): List<PluginJar> {
    val needed =
        PluginGraph(all.map { it.descriptor }, project).neededBy(downloading.map { it.descriptor })
    val jars = all.filter { it.descriptor in needed }
    val isAlone = project !in needed && !isAnyLocal(jars - downloading.toSet())
    return if (isAlone) jars.sortedBy { it.fileName } else emptyList()
  }

  companion object {
    private val PLUGIN_JAR = Regex("""plugins/[^/]+\.jar""", RegexOption.IGNORE_CASE)
    private const val EGRESS_NAT = "nat"

    /** Paper 1.20.5. */
    private const val MOJANG_SINCE_MINOR = 20
    private const val MOJANG_SINCE_PATCH = 5

    /** Why [recipe] takes a first start, whatever its plugins are. Null when that is up to them. */
    fun neededBy(recipe: PropelToml): String? =
        when {
          recipe.snapshot.bake == true -> "propel.toml asks for a first start (snapshot.bake)"
          bringsPluginAsFile(recipe) -> "propel.toml copies a plugin's jar into plugins/"
          else -> null
        }

    /** Such a jar may be one more plugin, or stand for one that the recipe names as well. */
    private fun bringsPluginAsFile(recipe: PropelToml) =
        (recipe.files.map { it.dest } + recipe.server.seedFiles.map { it.dest }).any {
          PLUGIN_JAR.matches(RecipePaths.normalize(it).orEmpty())
        }

    /**
     * Whether a plugin that downloads something would go without in a server that starts once. Only
     * Propel's bake has a network then. `bake = false` says that nobody needs one.
     */
    private fun lacksNetwork(recipe: PropelToml) =
        recipe.network.egress != EGRESS_NAT && recipe.snapshot.bake != false

    /** Only who builds the jar can do something about it. */
    private fun translating(plugin: PluginJar): String {
      val problem = "Paper first has to translate ${plugin.fileName}"
      if (plugin.source !is PluginSource.Path) return problem
      return "$problem, again after each change of it\n" +
          "If that plugin uses no server internals by Spigot's names, spare it that: put " +
          "'paperweight-mappings-namespace: mojang' into the manifest of its jar"
    }

    /** The way out is only for whoever [builds][isAnyLocal] a plugin that is in the same server. */
    private fun downloading(plugin: PluginJar, isAnyLocal: Boolean): String {
      val problem = "${plugin.fileName} may download what it needs as it first starts"
      if (!isAnyLocal) return problem
      return "$problem, again after each change of a plugin\n" +
          "With egress = \"nat\" under [network] in propel.toml every server has a network, " +
          "and such a change takes seconds"
    }

    /** Whether one of [plugins] is a file here, which may change at any time. */
    private fun isAnyLocal(plugins: List<PluginJar>) = plugins.any {
      it.source is PluginSource.Path
    }

    /**
     * Whether [server] translates a plugin's names as it loads it, as Paper did from 1.20.5 until
     * Minecraft came without obfuscation. It keeps the result, so a first start saves each restored
     * server from doing so again. True where the version does not tell.
     */
    private fun translates(server: ServerSpec): Boolean {
      val (major) = numbersOf(server) ?: return true
      return major == 1 && hasMojangNames(server)
    }

    /**
     * Whether Minecraft's classes have Mojang's names in [server], and not Spigot's. True where the
     * version does not tell.
     */
    fun hasMojangNames(server: ServerSpec): Boolean {
      val (major, minor, patch) = numbersOf(server) ?: return true
      return major > 1 ||
          minor > MOJANG_SINCE_MINOR ||
          minor == MOJANG_SINCE_MINOR && patch >= MOJANG_SINCE_PATCH
    }

    private fun numbersOf(server: ServerSpec): List<Int>? {
      val version = (server.source as? ServerSource.Managed)?.version ?: return null
      return version.split('.').map { it.toIntOrNull() ?: return null } + listOf(0, 0)
    }
  }
}
