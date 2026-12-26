package dev.propelmc.cli.config

import java.io.File
import java.io.IOException
import java.io.InputStream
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

/**
 * What a plugin's jar says about how it starts. **The companion's `JarDescriptor` mirrors this**,
 * as far as it decides who has to wait, and down to what is taken for wrong.
 */
data class PluginDescriptor(
    val name: String,
    val provides: List<String> = emptyList(),
    val depend: List<String> = emptyList(),
    val softdepend: List<String> = emptyList(),
    val loadbefore: List<String> = emptyList(),
    /**
     * Who else is to wait for their data with the project's plugin, which no jar says: `keep_data`
     * under `[dev]`. They start no later or earlier than they would beside it.
     */
    val keepData: List<String> = emptyList(),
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
    /**
     * Whether it uses Mojang's names for Minecraft's classes, so that no Paper has to translate it.
     * Unless the manifest says whose, a Paper plugin does, and one of Bukkit's has Spigot's.
     */
    val isMojangMapped: Boolean = false,
    /**
     * Of a Paper plugin, what the `plugin.yml` says that it has for Bukkit's servers, with the
     * order that Paper would mind. Null without one, and where that would be another plugin, less
     * of it, or one that needs more than is sure to be there.
     */
    val forBukkit: PluginDescriptor? = null,
    /** Its main class. */
    val main: String? = null,
    /** What its log lines begin with instead of its name. */
    val prefix: String? = null,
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

    /** What of a Paper plugin only a starting server runs. */
    private val BOOT_ONLY = listOf("bootstrapper", PAPER_LOADER)

    private const val MAIN = "main"
    private const val VERSION = "version"
    private const val PROVIDES = "provides"
    private const val DEPEND = "depend"
    private const val SOFTDEPEND = "softdepend"
    private const val LOADBEFORE = "loadbefore"

    /** Without it, Bukkit takes the plugin for one from before 1.13, and changes its code. */
    private const val API_VERSION = "api-version"

    /** Far more than any descriptor has, and nothing to fill the memory with. */
    private const val MAX_YML_BYTES = 1 shl 20

    /** What a build writes into the manifest of a jar with Mojang's names, as Paper reads it. */
    private const val NAMESPACE = "paperweight-mappings-namespace"
    private val MOJANG_NAMESPACES = setOf("mojang", "mojang+yarn")

    private const val LIBRARIES = "libraries"
    private const val COMMANDS = "commands"
    private const val PERMISSIONS = "permissions"
    private val LISTS = listOf(PROVIDES, DEPEND, SOFTDEPEND, LOADBEFORE, "authors", "contributors")
    private const val STARTUP = "STARTUP"
    private val LOAD_ORDERS = setOf(STARTUP, "POSTWORLD")

    /** What Paper would have to download for a plugin of Bukkit's. */
    private val DOWNLOADS = listOf(LIBRARIES, BUKKIT_LOADER)

    /** Bukkit's own rule. */
    private val VALID_NAME = Regex("[A-Za-z0-9 _.-]+")
    private val NO_LETTER = Regex("\\W")

    /** Null for a jar that cannot be read, or that holds no plugin which Paper would take. */
    fun read(jar: Path): PluginDescriptor? =
        try {
          // Unverified: a broken signature must not hide the plugin. Paper logs it if it minds.
          JarFile(jar.toFile(), false).use { read(Contents.of(it)) }
        } catch (_: IOException) {
          null
        } catch (_: YAMLException) {
          null // With a tag, say. Paper may read it all the same.
        }

    /**
     * What stands in [directory], as a build puts the resources there. Null when there is no
     * descriptor.
     */
    @Throws(IOException::class)
    fun ofResources(directory: File): PluginDescriptor? {
      val files = Contents { File(directory, it).takeIf(File::isFile)?.inputStream() }
      val name = listOf(PAPER_PLUGIN_YML, PLUGIN_YML).find { File(directory, it).isFile }
      try {
        return name?.let { read(files) ?: throw IOException("$it has no name that Paper takes") }
      } catch (e: YAMLException) {
        throw IOException("$name is not valid YAML: ${e.message}", e)
      }
    }

    /** What a plugin has, by the paths in its jar. */
    private class Contents(val namespace: String? = null, val open: (String) -> InputStream?) {
      companion object {
        fun of(jar: JarFile) =
            Contents(jar.manifest?.mainAttributes?.getValue(NAMESPACE)) { path ->
              jar.getEntry(path)?.let(jar::getInputStream)
            }
      }
    }

    private fun read(jar: Contents): PluginDescriptor? {
      // Where there are both, Paper goes by its own and by nothing in the other.
      val paper =
          jar.yaml(PAPER_PLUGIN_YML)
              ?: return jar.yaml(PLUGIN_YML)?.let { describe(jar, it, isPaper = false) }
      return describe(jar, paper, isPaper = true)?.let {
        it.copy(forBukkit = forBukkit(jar, paper, it))
      }
    }

    private fun forBukkit(jar: Contents, paper: Map<*, *>, plugin: PluginDescriptor) =
        try {
          jar.takeIf { BOOT_ONLY.all { paper[it] == null } }
              ?.yaml(PLUGIN_YML)
              ?.takeIf { it[MAIN] == paper[MAIN] && it[API_VERSION] != null && isTakenByBukkit(it) }
              ?.takeIf { yml -> DOWNLOADS.all { yml[it] == null } }
              ?.let { describe(jar, it, isPaper = false) }
              ?.takeIf { it.isAsGoodAs(plugin) }
              ?.inOrderOf(plugin)
        } catch (_: IOException) {
          null // Paper does not read it, so it is no reason to refuse the plugin.
        } catch (_: YAMLException) {
          null
        }

    /** Paper never reads this one, so nobody may have noticed what is wrong with it. */
    private fun isTakenByBukkit(yml: Map<*, *>): Boolean =
        yml[MAIN] != null &&
            yml[VERSION] != null &&
            LISTS.map(yml::get).all { it == null || it is List<*> && null !in it } &&
            isTable(yml[PERMISSIONS]) &&
            isTable(yml[COMMANDS]) &&
            (yml[COMMANDS] as? Map<*, *>).orEmpty().values.all(::isTable) &&
            loadOf(yml).let { it == null || it in LOAD_ORDERS }

    private fun isTable(value: Any?) = value == null || value is Map<*, *>

    /** Whether it is the plugin [paper], starts with it, and needs nobody whom that could miss. */
    private fun PluginDescriptor.isAsGoodAs(paper: PluginDescriptor) =
        name == paper.name &&
            paper.depend.containsAll(depend) &&
            provides.containsAll(paper.provides) &&
            startsEarly == paper.startsEarly

    /** Also after and before whom [paper] would come, without needing any of them. */
    private fun PluginDescriptor.inOrderOf(paper: PluginDescriptor) =
        copy(
            softdepend =
                (softdepend + (paper.depend + paper.softdepend - paper.loadbefore.toSet()))
                    .distinct(),
            loadbefore = (loadbefore + paper.loadbefore).distinct(),
        )

    /** What [yml] says, which is a `paper-plugin.yml` if it [isPaper]. */
    private fun describe(jar: Contents, yml: Map<*, *>, isPaper: Boolean): PluginDescriptor? {
      val name = yml["name"]?.toString()?.takeIf(VALID_NAME::matches) ?: return null
      val ofPaper = if (isPaper) paperDependencies(yml) else null
      return PluginDescriptor(
          name = nameOf(name),
          provides = yml.names(PROVIDES),
          depend = ofPaper?.called { it.isRequired } ?: yml.names(DEPEND),
          softdepend = ofPaper?.called { !it.isRequired } ?: yml.names(SOFTDEPEND),
          loadbefore = ofPaper?.called { it.isAfter } ?: yml.names(LOADBEFORE),
          startsEarly = loadOf(yml) == STARTUP,
          isPaperPlugin = isPaper,
          downloads =
              yml.names(LIBRARIES).isNotEmpty() ||
                  yml[if (isPaper) PAPER_LOADER else BUKKIT_LOADER] != null,
          isMojangMapped =
              if (jar.namespace == null) isPaper else jar.namespace in MOJANG_NAMESPACES,
          main = yml[MAIN]?.toString(),
          prefix = yml["prefix"]?.toString(),
      )
    }

    /** As Bukkit reads it. */
    private fun loadOf(yml: Map<*, *>) =
        yml["load"]?.toString()?.replace(NO_LETTER, "")?.uppercase()

    private fun Contents.yaml(entry: String): Map<*, *>? {
      val bytes = open(entry)?.use { it.readNBytes(MAX_YML_BYTES + 1) } ?: return null
      if (bytes.size > MAX_YML_BYTES) throw IOException("$entry is too large")
      // Only plain values: a descriptor is data from elsewhere, and must not make objects here.
      val yaml = Yaml(SafeConstructor(LoaderOptions()))
      return yaml.load<Any?>(bytes.decodeToString()) as? Map<*, *>
          ?: throw IOException("$entry is no table")
    }

    private fun Map<*, *>.names(key: String): List<String> =
        (get(key) as? List<*>).orEmpty().filterNotNull().map { nameOf(it.toString()) }

    /** What a `paper-plugin.yml` has to say about another plugin. */
    private class PaperDependency(
        name: String,
        val isRequired: Boolean,
        /**
         * Whether it is to load after the plugin, which then says `loadbefore` in Bukkit's terms.
         */
        val isAfter: Boolean = false,
    ) {
      val name = nameOf(name)
    }

    private fun List<PaperDependency>.called(predicate: (PaperDependency) -> Boolean) =
        filter(predicate).map { it.name }.distinct()

    /**
     * In the form that Paper has now, with a table for the plugin and one for its bootstrapper, and
     * in the one it had at first, with three lists. Also what it does not want on its class path,
     * which Paper's `PluginMeta` keeps to itself: without one that is required, the plugin does not
     * load. Only the lists take a plugin for optional that does not say.
     */
    private fun paperDependencies(yml: Map<*, *>): List<PaperDependency> =
        listOf("server", "bootstrap")
            .flatMap {
              ((yml["dependencies"] as? Map<*, *>)?.get(it) as? Map<*, *>).orEmpty().entries
            }
            .filter { (_, options) -> options != null } // As Paper, which skips it.
            .map { (name, options) ->
              val said = options as? Map<*, *> ?: emptyMap<Any, Any>()
              PaperDependency(
                  "$name",
                  isRequired = !said.says("required", "false"),
                  isAfter = said.says("load", "AFTER"),
              )
            } +
            listed(yml, "dependencies").map {
              PaperDependency("${it["name"]}", isRequired = it.says("required", "true"))
            } +
            listed(yml, "load-before").map {
              PaperDependency("${it["name"]}", isRequired = false, isAfter = true)
            } +
            listed(yml, "load-after").map { PaperDependency("${it["name"]}", isRequired = false) }

    private fun Map<*, *>.says(key: String, value: String) =
        get(key)?.toString().equals(value, ignoreCase = true)

    private fun listed(yml: Map<*, *>, key: String): List<Map<*, *>> =
        (yml[key] as? List<*>).orEmpty().filterIsInstance<Map<*, *>>().filter { it["name"] != null }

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
