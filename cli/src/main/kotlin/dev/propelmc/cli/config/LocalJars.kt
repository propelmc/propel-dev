package dev.propelmc.cli.config

import dev.propelmc.cli.gradle.ProjectMetadata
import java.io.File
import java.io.IOException
import java.util.zip.ZipFile

/** What [RecipeSynthesizer] has to know about the jars a recipe names by path. */
interface LocalJars {
  /** The jars in the directory [path], relative to the project, or null when it is not one. */
  fun inDirectory(path: String): List<String>?

  /** The plugin's name in the `plugin.yml` or `paper-plugin.yml` of the jar [path], if any. */
  fun pluginName(path: String): String?
}

/**
 * Whether [jar] is the project's own plugin: by path, or by name, as an earlier version's jar is
 * the same plugin under another path.
 */
internal fun LocalJars.isOwnPlugin(jar: String, metadata: ProjectMetadata): Boolean =
    RecipePaths.normalize(jar) == RecipePaths.normalize(metadata.jarPath) ||
        pluginName(jar) == metadata.pluginName

/** [LocalJars] over the project's own files. */
class ProjectJars(private val projectDir: File) : LocalJars {

  override fun inDirectory(path: String): List<String>? {
    val dir = File(projectDir, path)
    if (!dir.isDirectory) return null
    return dir.listFiles { file -> file.isFile && isPluginJar(file.name) }
        .orEmpty()
        .map { "${RecipePaths.normalize(path) ?: "."}/${it.name}" }
        .sorted()
  }

  override fun pluginName(path: String): String? {
    val file = File(projectDir, path)
    if (!file.isFile) return null
    return try {
      ZipFile(file).use { zip ->
        listOf("paper-plugin.yml", "plugin.yml").firstNotNullOfOrNull { descriptor ->
          zip.getEntry(descriptor)
              ?.let { zip.getInputStream(it).reader().readText() }
              ?.let { NAME_LINE.find(it)?.groupValues?.get(1) }
        }
      }
    } catch (_: IOException) {
      null // Not a readable jar, which Propel reports better when it builds the snapshot.
    }
  }

  /** As Propel takes a directory's jars: any case, not hidden. */
  private fun isPluginJar(name: String) = !name.startsWith('.') && name.endsWith(".jar", true)

  private companion object {
    /** A plugin name has no spaces or quotes of its own, so one line and a regex will do. */
    val NAME_LINE = Regex("""^name:\s*['"]?([A-Za-z0-9_.-]+)""", RegexOption.MULTILINE)
  }
}
