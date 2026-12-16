package dev.propelmc.cli.config

import dev.propelmc.cli.gradle.ProjectMetadata
import java.io.File
import java.nio.file.Path

/** What [RecipeSynthesizer] has to know about the jars of a recipe. */
interface LocalJars {
  /** The jars in the directory [path], relative to the project, or null when it is not one. */
  fun inDirectory(path: String): List<String>?

  /** The plugin's name in the `plugin.yml` or `paper-plugin.yml` of the jar [path], if any. */
  fun pluginName(path: String): String?

  /** The plugins that [source] brings, or null when it is not known which, or what is in one. */
  fun pluginsOf(source: PluginSource): List<PluginJar>?

  /** Whether [plugin] does not come up at its first start without a network. Takes a while. */
  fun downloads(plugin: PluginJar): Boolean
}

/**
 * Whether [jar] is the project's own plugin: by path, or by name, as an earlier version's jar is
 * the same plugin under another path.
 */
internal fun LocalJars.isOwnPlugin(jar: String, metadata: ProjectMetadata): Boolean =
    RecipePaths.normalize(jar) == RecipePaths.normalize(metadata.jarPath) ||
        metadata.isCalled(pluginName(jar))

/** Whether [name], which a jar's descriptor says, is the project's own plugin's. */
internal fun ProjectMetadata.isCalled(name: String?): Boolean =
    name == PluginDescriptor.nameOf(pluginName)

/** The jar of a plugin from elsewhere, as this machine has it: [file] is called something else. */
class RemoteJar(val fileName: String, val file: Path)

/** [LocalJars] over the project's own files and those [remote] ones that are here by now. */
class ProjectJars(
    private val projectDir: File,
    private val remote: Map<PluginSource.Remote, RemoteJar> = emptyMap(),
    private val descriptors: PluginDescriptors = PluginDescriptors(),
) : LocalJars {

  override fun inDirectory(path: String): List<String>? {
    val dir = File(projectDir, path)
    if (!dir.isDirectory) return null
    return dir.listFiles { file -> file.isFile && isPluginJar(file.name) }
        .orEmpty()
        .map { "${RecipePaths.normalize(path) ?: "."}/${it.name}" }
        .sorted()
  }

  override fun pluginName(path: String): String? =
      descriptors.of(File(projectDir, path).toPath())?.name

  override fun downloads(plugin: PluginJar): Boolean =
      plugin.descriptor.downloads || descriptors.hasStartupDownloads(plugin.file)

  override fun pluginsOf(source: PluginSource): List<PluginJar>? =
      when (source) {
        is PluginSource.Remote ->
            remote[source]?.let { jar -> plugin(source, jar.fileName, jar.file)?.let(::listOf) }
        is PluginSource.Path -> {
          val paths = inDirectory(source.path) ?: listOf(source.path)
          val plugins = paths.mapNotNull { path ->
            val file = File(projectDir, path)
            plugin(PluginSource.Path(path), file.name, file.toPath())
          }
          plugins.takeIf { it.size == paths.size }
        }
      }

  private fun plugin(source: PluginSource, fileName: String, file: Path): PluginJar? =
      descriptors.of(file)?.let { PluginJar(source, fileName, file, it) }

  /** As Propel takes a directory's jars: any case, not hidden. */
  private fun isPluginJar(name: String) = !name.startsWith('.') && name.endsWith(".jar", true)
}
