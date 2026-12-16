package dev.propelmc.cli.config

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.jar.JarFile
import org.yaml.snakeyaml.LoaderOptions
import org.yaml.snakeyaml.Yaml
import org.yaml.snakeyaml.constructor.SafeConstructor
import org.yaml.snakeyaml.error.YAMLException

/** One plugin of a recipe, with its jar on this machine. */
class PluginJar(
    /** The entry that brings this jar alone, also where the recipe names its directory. */
    val source: PluginSource,
    /** What it is called in the server's `plugins`. */
    val fileName: String,
    val file: Path,
    val descriptor: PluginDescriptor,
)

/** What a plugin's jar says about how it starts. */
data class PluginDescriptor(
    val name: String,
    val provides: List<String> = emptyList(),
    val depend: List<String> = emptyList(),
    val softdepend: List<String> = emptyList(),
    val loadbefore: List<String> = emptyList(),
    /** `load: STARTUP`: it is there before the worlds are. */
    val startsEarly: Boolean = false,
    /**
     * Whether it has a `paper-plugin.yml`, with or without a `bootstrapper`. Paper loads such a
     * plugin only as the server starts.
     */
    val isPaperPlugin: Boolean = false,
    /**
     * Whether its first start has to download something: `libraries`, a `loader`, or its own way.
     */
    val downloads: Boolean = false,
    /** Whether it is compiled against Mojang's names, so that no Paper has to translate it. */
    val isMojangMapped: Boolean = false,
) {
  companion object {
    private const val PLUGIN_YML = "plugin.yml"
    private const val PAPER_PLUGIN_YML = "paper-plugin.yml"

    /** Far more than any descriptor has, and nothing to fill the memory with. */
    private const val MAX_YML_BYTES = 1 shl 20

    /** What a build writes into the manifest of a jar with Mojang's names, as Paper reads it. */
    private const val NAMESPACE = "paperweight-mappings-namespace"
    private val MOJANG_NAMESPACES = setOf("mojang", "mojang+yarn")

    /** Bukkit's own rule. */
    private val VALID_NAME = Regex("[A-Za-z0-9 _.-]+")

    /** Null for a jar that cannot be read, or that holds no plugin which Paper would take. */
    fun read(jar: Path): PluginDescriptor? =
        try {
          JarFile(jar.toFile()).use(::read)
        } catch (_: IOException) {
          null
        } catch (_: YAMLException) {
          null // With a tag, say. Paper may read it all the same.
        }

    private fun read(jar: JarFile): PluginDescriptor? {
      val paper = jar.yaml(PAPER_PLUGIN_YML)
      // Where there are both, Paper goes by its own and by nothing in the other.
      val main = paper ?: jar.yaml(PLUGIN_YML) ?: return null
      val name = main["name"]?.toString()?.takeIf(VALID_NAME::matches) ?: return null
      val ofPaper = paper?.let(::paperDependencies).orEmpty()
      return PluginDescriptor(
          name = nameOf(name),
          provides = main.names("provides"),
          depend = main.names("depend") + ofPaper.called(Relation.NEEDED),
          softdepend = main.names("softdepend") + ofPaper.called(Relation.USED),
          loadbefore = main.names("loadbefore") + ofPaper.called(Relation.PRECEDED),
          startsEarly = main["load"]?.toString().equals("STARTUP", ignoreCase = true),
          isPaperPlugin = paper != null,
          downloads =
              main.names("libraries").isNotEmpty() ||
                  paper?.containsKey("loader") == true ||
                  StartupDownloads.isIn(jar),
          isMojangMapped = jar.manifest?.mainAttributes?.getValue(NAMESPACE) in MOJANG_NAMESPACES,
      )
    }

    private fun JarFile.yaml(entry: String): Map<*, *>? {
      val found = getEntry(entry) ?: return null
      val bytes = getInputStream(found).use { it.readNBytes(MAX_YML_BYTES + 1) }
      if (bytes.size > MAX_YML_BYTES) throw IOException("$entry is too large")
      // Only plain values: a descriptor is data from elsewhere, and must not make objects here.
      val yaml = Yaml(SafeConstructor(LoaderOptions()))
      return yaml.load<Any?>(bytes.decodeToString()) as? Map<*, *>
          ?: throw IOException("$entry is no table")
    }

    private fun Map<*, *>.names(key: String): List<String> =
        (get(key) as? List<*>).orEmpty().filterNotNull().map { nameOf(it.toString()) }

    /** What a `paper-plugin.yml` has to say about another plugin, in the terms of Bukkit's. */
    private enum class Relation {
      /** A `depend`. */
      NEEDED,
      /** A `softdepend`. */
      USED,
      /** A `loadbefore`. */
      PRECEDED,
    }

    private fun Map<String, Relation>.called(relation: Relation) =
        filterValues { it == relation }.keys.toList()

    /** In either of the two forms that Paper has had, and for its bootstrapper as for itself. */
    private fun paperDependencies(yml: Map<*, *>): Map<String, Relation> =
        when (val declared = yml["dependencies"]) {
              is List<*> ->
                  declared.filterIsInstance<Map<*, *>>().mapNotNull { entry ->
                    entry["name"]?.let { nameOf(it.toString()) to relationOf(entry) }
                  }
              is Map<*, *> ->
                  listOf("server", "bootstrap")
                      .flatMap { (declared[it] as? Map<*, *>).orEmpty().entries }
                      .map { (name, options) -> nameOf(name.toString()) to relationOf(options) }
              else -> emptyList()
            }
            // The stronger of two: what is needed once has to be there.
            .groupBy({ it.first }, { it.second })
            .mapValues { (_, relations) -> relations.min() }

    private fun relationOf(options: Any?): Relation {
      val said = options as? Map<*, *>
      return when {
        said?.get("required") != false -> Relation.NEEDED
        said["load"]?.toString().equals("AFTER", ignoreCase = true) -> Relation.PRECEDED
        else -> Relation.USED
      }
    }

    /** As Bukkit has it. */
    private fun nameOf(text: String) = text.replace(' ', '_')
  }
}

/** Reads [PluginDescriptor]s, each once per version of its file, as it takes going through all. */
class PluginDescriptors {
  private data class Version(val file: Path, val modified: Long, val size: Long)

  private val known = ConcurrentHashMap<Version, PluginDescriptor>()

  /** Null where [PluginDescriptor.read] is, or where there is no such file. */
  fun of(file: Path): PluginDescriptor? {
    if (!Files.isRegularFile(file)) return null
    val version = Version(file, file.toFile().lastModified(), file.toFile().length())
    return known[version] ?: PluginDescriptor.read(file)?.also { known[version] = it }
  }
}
