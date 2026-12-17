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
     * Whether Paper may have to download something for it: `libraries`, or what a loader of its own
     * asks for. What the plugin downloads itself, [StartupDownloads] finds.
     */
    val downloads: Boolean = false,
    /** Whether it is compiled against Mojang's names, so that no Paper has to translate it. */
    val isMojangMapped: Boolean = false,
    /**
     * Of a Paper plugin, what the `plugin.yml` says that it has for Bukkit's servers, with the
     * order that Paper would mind. Null without one, and where that would be another plugin, or
     * less of it.
     */
    val forBukkit: PluginDescriptor? = null,
) {
  /**
   * What the plugin is to a server that has started. Such a one loads no Paper plugin, but the
   * companion can take it for Bukkit's. Null for one that only a starting server can load.
   */
  val whenRunning: PluginDescriptor?
    get() = if (isPaperPlugin) forBukkit else this

  companion object {
    private const val PLUGIN_YML = "plugin.yml"
    private const val PAPER_PLUGIN_YML = "paper-plugin.yml"

    /** What names a plugin's loader: in a `paper-plugin.yml`, and in a `plugin.yml`. */
    private const val PAPER_LOADER = "loader"
    private const val BUKKIT_LOADER = "paper-plugin-loader"

    /**
     * What of a Paper plugin only a starting server runs. Mirror of the companion's
     * `PluginInstaller.BOOT_ONLY`.
     */
    private val BOOT_ONLY = listOf("bootstrapper", PAPER_LOADER)

    /**
     * Another one for Bukkit makes another plugin. The companion's `PluginInstaller` checks, too.
     */
    private const val MAIN = "main"

    /** Without it, Bukkit takes the plugin for one from before 1.13, and changes its code. */
    private const val API_VERSION = "api-version"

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
          // Unverified, as Paper reads it: a library's signature that was shaded in fits nothing.
          JarFile(jar.toFile(), false).use(::read)
        } catch (_: IOException) {
          null
        } catch (_: YAMLException) {
          null // With a tag, say. Paper may read it all the same.
        }

    private fun read(jar: JarFile): PluginDescriptor? {
      // Where there are both, Paper goes by its own and by nothing in the other.
      val paper =
          jar.yaml(PAPER_PLUGIN_YML)
              ?: return jar.yaml(PLUGIN_YML)?.let { describe(jar, it, isPaper = false) }
      return describe(jar, paper, isPaper = true)?.let {
        it.copy(forBukkit = forBukkit(jar, paper, it))
      }
    }

    private fun forBukkit(jar: JarFile, paper: Map<*, *>, plugin: PluginDescriptor) =
        try {
          jar.takeIf { BOOT_ONLY.none(paper::containsKey) }
              ?.yaml(PLUGIN_YML)
              ?.takeIf { it[MAIN] == paper[MAIN] && API_VERSION in it }
              ?.let { describe(jar, it, isPaper = false) }
              ?.takeIf { it.name == plugin.name }
              ?.inOrderOf(plugin)
        } catch (_: IOException) {
          null // Paper does not read it, so it is no reason to refuse the plugin.
        } catch (_: YAMLException) {
          null
        }

    /** Also after and before whom [paper] would come, without needing any of them. */
    private fun PluginDescriptor.inOrderOf(paper: PluginDescriptor) =
        copy(
            softdepend =
                (softdepend + (paper.depend + paper.softdepend - paper.loadbefore.toSet()))
                    .distinct(),
            loadbefore = (loadbefore + paper.loadbefore).distinct(),
        )

    /** What [yml] says, which is a `paper-plugin.yml` if it [isPaper]. */
    private fun describe(jar: JarFile, yml: Map<*, *>, isPaper: Boolean): PluginDescriptor? {
      val name = yml["name"]?.toString()?.takeIf(VALID_NAME::matches) ?: return null
      val ofPaper = if (isPaper) paperDependencies(yml) else null
      return PluginDescriptor(
          name = nameOf(name),
          provides = yml.names("provides"),
          depend = ofPaper?.called { it.isRequired } ?: yml.names("depend"),
          softdepend = ofPaper?.called { !it.isRequired } ?: yml.names("softdepend"),
          loadbefore = ofPaper?.called { it.isAfter } ?: yml.names("loadbefore"),
          startsEarly = yml["load"]?.toString().equals("STARTUP", ignoreCase = true),
          isPaperPlugin = isPaper,
          downloads =
              yml.names("libraries").isNotEmpty() ||
                  yml.containsKey(if (isPaper) PAPER_LOADER else BUKKIT_LOADER),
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

    /** What a `paper-plugin.yml` has to say about another plugin. */
    private class PaperDependency(val name: String, options: Any?) {
      private val said = options as? Map<*, *>
      val isRequired = said?.get("required") != false
      /** Whether it is to load after the plugin, which then says `loadbefore` in Bukkit's terms. */
      val isAfter = said?.get("load")?.toString().equals("AFTER", ignoreCase = true)
    }

    private fun List<PaperDependency>.called(predicate: (PaperDependency) -> Boolean) =
        filter(predicate).map { it.name }.distinct()

    /**
     * In either of the two forms that Paper has had, and for its bootstrapper as for itself. Also
     * what it does not want on its class path, which Paper's `PluginMeta` keeps to itself: without
     * one that is required, the plugin does not load. **Mirrors the companion's
     * `PaperDependencies`.**
     */
    private fun paperDependencies(yml: Map<*, *>): List<PaperDependency> =
        when (val declared = yml["dependencies"]) {
          is List<*> ->
              declared.filterIsInstance<Map<*, *>>().mapNotNull { entry ->
                entry["name"]?.let { PaperDependency(nameOf(it.toString()), entry) }
              }
          is Map<*, *> ->
              listOf("server", "bootstrap")
                  .flatMap { (declared[it] as? Map<*, *>).orEmpty().entries }
                  .map { (name, options) -> PaperDependency(nameOf(name.toString()), options) }
          else -> emptyList()
        }

    /** A plugin's name as Bukkit has it. */
    internal fun nameOf(text: String) = text.replace(' ', '_')
  }
}

/** Reads what [PluginDescriptor] and [StartupDownloads] do, once per version of each file. */
class PluginDescriptors {
  private data class Version(val file: Path, val modified: Long, val size: Long)

  private val known = ConcurrentHashMap<Version, PluginDescriptor>()
  private val downloading = ConcurrentHashMap<Version, Boolean>()

  /** Null where [PluginDescriptor.read] is, or where there is no such file. */
  fun of(file: Path): PluginDescriptor? {
    if (!Files.isRegularFile(file)) return null
    val version = versionOf(file)
    return known[version] ?: PluginDescriptor.read(file)?.also { known[version] = it }
  }

  fun hasStartupDownloads(file: Path): Boolean =
      downloading.computeIfAbsent(versionOf(file)) { StartupDownloads.isIn(file) }

  private fun versionOf(file: Path) =
      Version(file, file.toFile().lastModified(), file.toFile().length())
}
