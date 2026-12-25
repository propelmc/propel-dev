package dev.propelmc.companion.host

import java.io.File
import java.io.IOException
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.Path
import java.util.jar.Attributes
import java.util.jar.JarFile
import java.util.jar.Manifest
import org.yaml.snakeyaml.LoaderOptions
import org.yaml.snakeyaml.Yaml
import org.yaml.snakeyaml.constructor.SafeConstructor
import org.yaml.snakeyaml.error.YAMLException

/**
 * What a plugin's jar says about how it starts. **Mirrors the CLI's `PluginDescriptor`, down to
 * what each takes for wrong**: whichever of the two looks, the same plugins have to wait.
 */
internal class JarDescriptor(
    /** To a starting server, which goes by a `paper-plugin.yml` where there is one. */
    val node: PluginNode,
    /** The class that both descriptors have to name, where there are two. */
    val main: String?,
    /** Paper loads such a plugin only as the server starts. */
    val isPaperPlugin: Boolean,
    /**
     * Of a Paper plugin, what the `plugin.yml` beside says that it has for Bukkit's servers, with
     * the order that Paper would mind. Null without one, and where that would be another plugin,
     * less of it, or one that needs more than is sure to be there.
     */
    private val forBukkit: PluginNode?,
) {
  /**
   * What the plugin is to a server that has started, which loads a Paper plugin as Bukkit's, or
   * null for one that only a starting server can load.
   */
  val whenRunning: PluginNode?
    get() = if (isPaperPlugin) forBukkit else node

  companion object {
    private const val MAIN = "main"
    private const val VERSION = "version"
    private const val PROVIDES = "provides"
    private const val DEPEND = "depend"
    private const val SOFTDEPEND = "softdepend"
    private const val LOADBEFORE = "loadbefore"

    /** What of a Paper plugin only a starting server runs. */
    private val BOOT_ONLY = listOf("bootstrapper", "loader")

    /** Without it, Bukkit takes the plugin for one from before 1.13, and changes its code. */
    private const val API_VERSION = "api-version"
    private const val MAX_YML_BYTES = 1 shl 20
    private const val NAMESPACE = "paperweight-mappings-namespace"
    private const val COMMANDS = "commands"
    private const val PERMISSIONS = "permissions"
    private val LISTS = listOf(PROVIDES, DEPEND, SOFTDEPEND, LOADBEFORE, "authors", "contributors")
    private const val STARTUP = "STARTUP"
    private val LOAD_ORDERS = setOf(STARTUP, "POSTWORLD")

    /** What Paper would have to download for a plugin of Bukkit's. */
    private val DOWNLOADS = listOf("libraries", "paper-plugin-loader")
    private val VALID_NAME = Regex("[A-Za-z0-9 _.-]+")
    private val NO_LETTER = Regex("\\W")

    /** Null for a jar that cannot be read, or that holds no plugin which Paper would take. */
    fun read(jar: File): JarDescriptor? =
        try {
          // Unverified: a broken signature must not hide the plugin. Paper logs it if it minds.
          JarFile(jar, false).use(::read)
        } catch (_: IOException) {
          null
        } catch (_: YAMLException) {
          null
        }

    /**
     * Makes a Bukkit plugin of one that is Paper's as well, which the server would refuse to load
     * by now, or throws an [IOException] where that cannot be. The other entries of [jar] stay as
     * they are, compressed.
     */
    fun giveBukkitForm(jar: File) {
      if (JarFile(jar, false).use { it.getEntry(PAPER_PLUGIN_YML) } == null) return
      if (read(jar)?.forBukkit == null) {
        throw IOException("only a starting server can load ${jar.name}")
      }
      FileSystems.newFileSystem(jar.toPath()).use {
        Files.delete(it.getPath(PAPER_PLUGIN_YML))
        sayItsNames(it.getPath("META-INF"))
      }
    }

    /**
     * Writes into the manifest in [metaInf] that the plugin has Mojang's names, if it does not say.
     * Paper knows that of its own plugins, but takes one of Bukkit's for one with Spigot's, and
     * translates it.
     */
    private fun sayItsNames(metaInf: Path) {
      val file = metaInf.resolve("MANIFEST.MF")
      val manifest = Manifest()
      if (Files.exists(file)) Files.newInputStream(file).use(manifest::read)
      val attributes = manifest.mainAttributes
      if (attributes.getValue(NAMESPACE) != null) return
      attributes.putIfAbsent(Attributes.Name.MANIFEST_VERSION, "1.0")
      attributes.putValue(NAMESPACE, "mojang")
      Files.createDirectories(metaInf)
      Files.newOutputStream(file).use(manifest::write)
      // A signature of the manifest would not be right any more.
      Files.newDirectoryStream(metaInf, "*.SF").use { it.forEach(Files::delete) }
    }

    private fun read(jar: JarFile): JarDescriptor? {
      val paper = jar.yaml(PAPER_PLUGIN_YML)
      val yml = paper ?: jar.yaml(PLUGIN_YML) ?: return null
      return describe(yml, isPaper = paper != null)?.let {
        JarDescriptor(
            it,
            main = yml[MAIN]?.toString(),
            isPaperPlugin = paper != null,
            forBukkit = paper?.let { paper -> forBukkit(jar, paper, it) },
        )
      }
    }

    private fun forBukkit(jar: JarFile, paper: Map<*, *>, plugin: PluginNode): PluginNode? =
        try {
          jar.takeIf { BOOT_ONLY.all { paper[it] == null } }
              ?.yaml(PLUGIN_YML)
              ?.takeIf { it[MAIN] == paper[MAIN] && it[API_VERSION] != null && isTakenByBukkit(it) }
              ?.takeIf { yml -> DOWNLOADS.all { yml[it] == null } }
              ?.let { describe(it, isPaper = false) }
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
    private fun PluginNode.isAsGoodAs(paper: PluginNode) =
        name == paper.name &&
            paper.depend.containsAll(depend) &&
            provides.containsAll(paper.provides) &&
            startsEarly == paper.startsEarly

    /** Also after and before whom [paper] would come, without needing any of them. */
    private fun PluginNode.inOrderOf(paper: PluginNode) =
        copy(
            softdepend =
                (softdepend + (paper.depend + paper.softdepend - paper.loadbefore.toSet()))
                    .distinct(),
            loadbefore = (loadbefore + paper.loadbefore).distinct(),
        )

    /** What [yml] says, which is a `paper-plugin.yml` if it [isPaper]. */
    private fun describe(yml: Map<*, *>, isPaper: Boolean): PluginNode? {
      val name = yml["name"]?.toString()?.takeIf(VALID_NAME::matches) ?: return null
      val ofPaper = if (isPaper) paperDependencies(yml) else null
      return PluginNode(
          name = nameOf(name),
          provides = yml.names(PROVIDES),
          depend = ofPaper?.called { it.isRequired } ?: yml.names(DEPEND),
          softdepend = ofPaper?.called { !it.isRequired } ?: yml.names(SOFTDEPEND),
          loadbefore = ofPaper?.called { it.isAfter } ?: yml.names(LOADBEFORE),
          startsEarly = loadOf(yml) == STARTUP,
      )
    }

    /** As Bukkit reads it. */
    private fun loadOf(yml: Map<*, *>) =
        yml["load"]?.toString()?.replace(NO_LETTER, "")?.uppercase()

    private fun JarFile.yaml(entry: String): Map<*, *>? {
      val found = getEntry(entry) ?: return null
      val bytes = getInputStream(found).use { it.readNBytes(MAX_YML_BYTES + 1) }
      if (bytes.size > MAX_YML_BYTES) throw IOException("$entry is too large")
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
    private fun nameOf(text: String) = text.replace(' ', '_')
  }
}
