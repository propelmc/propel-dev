package dev.propelmc.gradle

import com.google.gson.GsonBuilder
import java.io.File
import org.gradle.api.DefaultTask
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.TaskAction
import org.gradle.api.tasks.UntrackedTask

/**
 * Writes `metadata.json`, the one thing the `propel-dev` CLI reads from a build.
 *
 * Every location arrives as a property, never through `Task.project`, so the task works under the
 * configuration cache. The plugin's own descriptor, read from the processed resources, wins over
 * the `propel { }` block: it is what the server will read.
 */
@UntrackedTask(because = "Cheap, and it records absolute paths that are only true on this machine")
abstract class MetadataTask : DefaultTask() {
  @get:Input abstract val pluginName: Property<String>
  @get:Input @get:Optional abstract val mainClass: Property<String>
  @get:Input @get:Optional abstract val apiVersion: Property<String>
  @get:Input abstract val projectVersion: Property<String>
  @get:Input @get:Optional abstract val load: Property<String>
  @get:Input @get:Optional abstract val depend: ListProperty<String>
  @get:Input @get:Optional abstract val softDepend: ListProperty<String>

  /** The deployable jar, relative to the project directory, whether or not it is built yet. */
  @get:Input abstract val jarPath: Property<String>

  @get:Internal abstract val projectDirectory: DirectoryProperty
  @get:Internal abstract val classesDirs: ConfigurableFileCollection
  @get:Internal abstract val resourcesDir: DirectoryProperty
  @get:Internal abstract val runtimeClasspath: ConfigurableFileCollection

  /** What the plugin is compiled against or runs with, and no project of this build makes. */
  @get:Internal abstract val libraries: ConfigurableFileCollection
  @get:Internal abstract val rootDirectory: DirectoryProperty

  @get:OutputDirectory abstract val outputDir: DirectoryProperty

  @TaskAction
  fun writeMetadata() {
    val resources = resourcesDir.get().asFile
    val descriptor = PluginDescriptor.read(resources) ?: PluginDescriptor()
    val existingClassesDirs = classesDirs.files.filter { it.exists() }.map { it.absolutePath }
    val resolvedApiVersion = descriptor.apiVersion ?: apiVersion.orNull

    val metadata =
        mapOf(
            "jarPath" to jarPath.get(),
            "paperApiVersion" to (resolvedApiVersion ?: UNKNOWN),
            "mainClass" to (descriptor.main ?: mainClass.orNull ?: UNKNOWN),
            "pluginName" to (descriptor.name ?: pluginName.get()),
            "projectDir" to projectDirectory.get().asFile.absolutePath,
            "version" to projectVersion.get(),
            "classesDir" to
                (existingClassesDirs.firstOrNull()
                    ?: classesDirs.files.firstOrNull()?.absolutePath.orEmpty()),
            "classesDirs" to existingClassesDirs,
            "resourcesDir" to resources.absolutePath,
            "runtimeClasspath" to runtimeClasspath.files.map { it.absolutePath },
            "localJars" to localJars().map { it.absolutePath },
            // From these the CLI tells whose data to keep beside this plugin's.
            "depend" to descriptor.depend.ifEmpty { depend.get() },
            "softdepend" to descriptor.softDepend.ifEmpty { softDepend.get() },
            "loadbefore" to descriptor.loadBefore,
            "provides" to descriptor.provides,
            // Any of the next three means "cannot be loaded late".
            "load" to (descriptor.load ?: load.orNull?.uppercase() ?: "POSTWORLD"),
            "bootstrapper" to descriptor.bootstrapper.orEmpty(),
            "paperPlugin" to descriptor.paperPlugin,
            "apiVersion" to resolvedApiVersion.orEmpty(),
        )

    val outFile = File(outputDir.get().asFile, "metadata.json")
    outFile.writeText(GsonBuilder().setPrettyPrinting().create().toJson(metadata))
    logger.info("Propel: wrote metadata to {}", outFile.path)
  }

  /**
   * The jars among the [libraries] that somebody has put beside the sources, and may put another
   * one in the place of. Not what Gradle has downloaded or made there.
   */
  private fun localJars(): List<File> {
    val root = rootDirectory.get().asFile
    return libraries.files.filter { file ->
      file.name.endsWith(".jar", ignoreCase = true) &&
          file.startsWith(root) &&
          file.relativeTo(root).invariantSeparatorsPath.split('/').none(OF_GRADLE::contains)
    }
  }

  private companion object {
    const val UNKNOWN = "unknown"
    val OF_GRADLE = setOf("build", ".gradle")
  }
}
