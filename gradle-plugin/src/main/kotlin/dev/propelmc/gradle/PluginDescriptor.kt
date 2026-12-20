package dev.propelmc.gradle

import java.io.File
import org.yaml.snakeyaml.LoaderOptions
import org.yaml.snakeyaml.Yaml
import org.yaml.snakeyaml.constructor.SafeConstructor
import org.yaml.snakeyaml.error.YAMLException

/**
 * What a processed plugin descriptor says about the plugin, read from the resources output so that
 * a hand-written file and a generated one are treated alike.
 *
 * The fields that matter to `propel-dev` beyond identity are [load], [bootstrapper] and
 * [paperPlugin]: each one means the companion cannot load the plugin late, so the CLI falls back to
 * deploying it natively.
 */
internal data class PluginDescriptor(
    val name: String? = null,
    val main: String? = null,
    val apiVersion: String? = null,
    val load: String? = null,
    val bootstrapper: String? = null,
    val paperPlugin: Boolean = false,
    val depend: List<String> = emptyList(),
    val softDepend: List<String> = emptyList(),
    val loadBefore: List<String> = emptyList(),
    /** Other names that it goes by. */
    val provides: List<String> = emptyList(),
) {
  companion object {
    const val PLUGIN_YML = "plugin.yml"
    const val PAPER_PLUGIN_YML = "paper-plugin.yml"

    /**
     * Reads the descriptor under [resourcesDir], or null when there is none. Paper ignores
     * `plugin.yml` when `paper-plugin.yml` is there, and so does this.
     */
    fun read(resourcesDir: File): PluginDescriptor? {
      val paper = File(resourcesDir, PAPER_PLUGIN_YML)
      if (paper.isFile) return fromPaperPluginYml(parse(paper))
      val bukkit = File(resourcesDir, PLUGIN_YML)
      if (bukkit.isFile) return fromPluginYml(parse(bukkit))
      return null
    }

    private fun parse(file: File): Map<*, *> {
      val loaded =
          try {
            file.reader().use { Yaml(SafeConstructor(LoaderOptions())).load<Any?>(it) }
          } catch (e: YAMLException) {
            throw IllegalStateException("Propel: ${file.name} is not valid YAML: ${e.message}", e)
          }
      return loaded as? Map<*, *>
          ?: throw IllegalStateException("Propel: ${file.name} must be a YAML mapping.")
    }

    private fun fromPluginYml(yml: Map<*, *>) =
        PluginDescriptor(
            name = yml.string("name"),
            main = yml.string("main"),
            apiVersion = yml.string("api-version"),
            load = loadOf(yml),
            depend = yml.strings("depend"),
            softDepend = yml.strings("softdepend"),
            loadBefore = yml.strings("loadbefore"),
            provides = yml.strings("provides"),
        )

    private fun fromPaperPluginYml(yml: Map<*, *>): PluginDescriptor {
      val server = (yml["dependencies"] as? Map<*, *>)?.get("server") as? Map<*, *>
      // A dependency is required unless it says otherwise, as in Paper's own parser.
      val (required, optional) =
          server.orEmpty().entries.partition { (_, value) ->
            (value as? Map<*, *>)?.get("required") != false
          }
      return PluginDescriptor(
          name = yml.string("name"),
          main = yml.string("main"),
          apiVersion = yml.string("api-version"),
          load = loadOf(yml),
          bootstrapper = yml.string("bootstrapper"),
          paperPlugin = true,
          depend = required.map { it.key.toString() },
          softDepend = optional.map { it.key.toString() },
          provides = yml.strings("provides"),
      )
    }

    /** As Bukkit reads it, which takes `start-up` as well. */
    private fun loadOf(yml: Map<*, *>): String? =
        yml.string("load")?.replace(NO_LETTER, "")?.uppercase()

    private val NO_LETTER = Regex("\\W")

    private fun Map<*, *>.string(key: String): String? = this[key]?.toString()

    private fun Map<*, *>.strings(key: String): List<String> =
        when (val value = this[key]) {
          null -> emptyList()
          is List<*> -> value.mapNotNull { it?.toString() }
          else -> listOf(value.toString())
        }
  }
}
