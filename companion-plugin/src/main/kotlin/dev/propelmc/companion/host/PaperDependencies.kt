package dev.propelmc.companion.host

import java.io.File
import java.io.IOException
import java.util.jar.JarFile
import org.bukkit.configuration.ConfigurationSection
import org.bukkit.configuration.InvalidConfigurationException
import org.bukkit.configuration.file.YamlConfiguration

/**
 * Whom a Paper plugin asks for in its `paper-plugin.yml`. Paper's API leaves out whom the plugin
 * does not want on its class path and whom only its bootstrapper needs, and yet refuses to load the
 * plugin without one that is required. **Mirrors `paperDependencies` in the CLI's
 * `PluginDescriptor`.**
 */
internal class PaperDependencies(val required: List<String>, val optional: List<String>) {

  companion object {
    val NONE = PaperDependencies(emptyList(), emptyList())

    /** None for a plugin that isn't Paper's, or that cannot be read. */
    fun of(jar: File): PaperDependencies {
      val yml = YamlConfiguration()
      yml.options().pathSeparator('\u0000') // A plugin's name may have a dot in it.
      try {
        val text =
            JarFile(jar).use { open ->
              open.getJarEntry(PAPER_PLUGIN_YML)?.let {
                open.getInputStream(it).reader().readText()
              }
            } ?: return NONE
        yml.loadFromString(text)
      } catch (_: IOException) {
        return NONE
      } catch (_: InvalidConfigurationException) {
        return NONE
      }
      val (required, optional) = declaredIn(yml).partition { (_, isRequired) -> isRequired }
      return PaperDependencies(required.map { it.first }, optional.map { it.first })
    }

    /** Each with whether it is required, in either of the two forms that Paper has had. */
    private fun declaredIn(yml: YamlConfiguration): List<Pair<String, Boolean>> {
      val old =
          yml.getMapList(DEPENDENCIES).mapNotNull { entry ->
            entry["name"]?.let { "$it" to (entry[REQUIRED] != false) }
          }
      val declared = yml.getConfigurationSection(DEPENDENCIES)
      return old +
          listOf("server", "bootstrap").flatMap { part ->
            declared?.getConfigurationSection(part)?.let(::declaredIn).orEmpty()
          }
    }

    private fun declaredIn(section: ConfigurationSection): List<Pair<String, Boolean>> =
        section.getKeys(false).map { name ->
          name to (section.getConfigurationSection(name)?.getBoolean(REQUIRED, true) ?: true)
        }

    private const val DEPENDENCIES = "dependencies"
    private const val REQUIRED = "required"
  }
}
