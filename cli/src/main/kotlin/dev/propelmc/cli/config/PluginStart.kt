package dev.propelmc.cli.config

import dev.propelmc.cli.gradle.ProjectMetadata

/** What the plugins of a recipe need of the server that its snapshot is of. */
internal sealed interface PluginStart {
  /** Their jars tell everything: who of them starts with the server, and who has to wait. */
  class Once(val split: PluginSplit) : PluginStart

  /**
   * The server has to start once before: to tell who they are, or to have one ready for its late
   * start. [reason] is for the user.
   */
  class Twice(val reason: String) : PluginStart
}

/** Reads from the jars how the plugins of a recipe start. */
internal class PluginStarts(private val jars: LocalJars) {

  /** [recipe] without the project's own plugin, which [metadata] is about. */
  fun of(recipe: PropelToml, metadata: ProjectMetadata): PluginStart {
    neededBy(recipe)?.let {
      return PluginStart.Twice(it)
    }
    val split =
        split(recipe, metadata)
            ?: return PluginStart.Twice("it takes a server to tell which plugins there are")
    return needsFirstStart(recipe, split)?.let(PluginStart::Twice) ?: PluginStart.Once(split)
  }

  private fun split(recipe: PropelToml, metadata: ProjectMetadata): PluginSplit? {
    val plugins = recipe.plugins.flatMap { jars.pluginsOf(it) ?: return null }
    return PluginClassifier.split(plugins, metadata.buildsOn)
  }

  private fun needsFirstStart(recipe: PropelToml, split: PluginSplit): String? {
    if (translates(recipe.server)) {
      split.waiting
          .find { !it.descriptor.isMojangMapped }
          ?.let {
            return "Paper first has to translate ${it.fileName}"
          }
    }
    if (!lacksNetwork(recipe)) return null
    return (split.staying + split.waiting).find(jars::downloads)?.let(::downloading)
  }

  companion object {
    private val PLUGIN_JAR = Regex("""plugins/[^/]+\.jar""", RegexOption.IGNORE_CASE)
    private const val EGRESS_NAT = "nat"

    /** Paper 1.20.5. */
    private const val TRANSLATES_SINCE_MINOR = 20
    private const val TRANSLATES_SINCE_PATCH = 5

    fun asksForFirstStart(recipe: PropelToml) = recipe.snapshot.bake == true

    /** Why [recipe] takes a first start, whatever its plugins are. Null when that is up to them. */
    fun neededBy(recipe: PropelToml): String? =
        when {
          asksForFirstStart(recipe) -> "propel.toml asks for a first start (snapshot.bake)"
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
    fun lacksNetwork(recipe: PropelToml) =
        recipe.network.egress != EGRESS_NAT && recipe.snapshot.bake != false

    fun downloading(plugin: PluginJar) =
        "${plugin.fileName} may download what it needs as it first starts"

    /**
     * Whether [server] translates a plugin's names as it loads it, as Paper did from 1.20.5 until
     * Minecraft came without obfuscation. It keeps the result, so a first start saves each restored
     * server from doing so again. True where the version does not tell.
     */
    fun translates(server: ServerSpec): Boolean {
      val version = (server.source as? ServerSource.Managed)?.version ?: return true
      val numbers = version.split('.').map { it.toIntOrNull() ?: return true }
      val (major, minor, patch) = numbers + listOf(0, 0)
      return major == 1 &&
          (minor > TRANSLATES_SINCE_MINOR ||
              minor == TRANSLATES_SINCE_MINOR && patch >= TRANSLATES_SINCE_PATCH)
    }
  }
}
