package dev.propelmc.gradle

import org.gradle.api.GradleException
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.artifacts.ArtifactView
import org.gradle.api.artifacts.component.ProjectComponentIdentifier
import org.gradle.api.file.FileCollection
import org.gradle.api.plugins.JavaPlugin
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.SourceSet
import org.gradle.api.tasks.SourceSetContainer
import org.gradle.api.tasks.bundling.Jar
import org.gradle.language.jvm.tasks.ProcessResources

/**
 * Generates `plugin.yml` from the `propel { }` block and describes the build to the `propel-dev`
 * CLI in `build/propel/metadata.json`.
 */
class PropelPlugin : Plugin<Project> {
  override fun apply(project: Project) {
    val extension = project.extensions.create("propel", PropelExtension::class.java, project)
    extension.apiVersion.convention(project.provider { detectPaperApiVersion(project) })

    val generatePluginYml =
        project.tasks.register(GENERATE_TASK, PluginYmlGenerateTask::class.java) { task ->
          task.group = GROUP
          task.description = "Generates plugin.yml from the propel { } block"
          wirePluginYmlInputs(project, extension, task)
          task.outputDir.set(project.layout.buildDirectory.dir("generated/propel"))
        }
    val metadata =
        project.tasks.register(METADATA_TASK, MetadataTask::class.java) { task ->
          task.description = "Builds the plugin jar and describes it for the propel-dev CLI"
        }
    val metadataFast =
        project.tasks.register(METADATA_FAST_TASK, MetadataTask::class.java) { task ->
          task.description = "Describes the compiled classes for the propel-dev CLI, without a jar"
          task.dependsOn("classes")
        }
    for (task in listOf(metadata, metadataFast)) {
      task.configure {
        it.group = GROUP
        wireMetadataInputs(project, extension, it)
      }
    }

    project.afterEvaluate {
      if (!project.plugins.hasPlugin(JavaPlugin::class.java)) {
        throw GradleException(
            "Propel: no 'jar' task found. Apply the Java or Kotlin JVM plugin beside dev.propelmc."
        )
      }
      val handWritten = handWrittenDescriptor(project)
      if (handWritten == null) {
        project.tasks.named("processResources", ProcessResources::class.java) {
          it.from(generatePluginYml)
        }
      } else {
        project.logger.info("Propel: {} found, skipping plugin.yml generation", handWritten)
      }

      metadata.configure { it.dependsOn(deployableJarTask(project)) }
      configureMappingsNamespace(project)
    }
  }

  /** The name of the descriptor the project ships in its own resources, if any. */
  private fun handWrittenDescriptor(project: Project): String? {
    val resourceDirs = mainSourceSet(project).resources.srcDirs
    return listOf(PluginDescriptor.PAPER_PLUGIN_YML, PluginDescriptor.PLUGIN_YML).firstOrNull { name
      ->
      resourceDirs.any { it.resolve(name).isFile }
    }
  }

  private fun mainSourceSet(project: Project): SourceSet =
      project.extensions
          .getByType(SourceSetContainer::class.java)
          .getByName(SourceSet.MAIN_SOURCE_SET_NAME)

  /** The fat jar when there is one, so bundled dependencies are deployed, else the plain jar. */
  private fun deployableJarTask(project: Project): String =
      if ("shadowJar" in project.tasks.names) "shadowJar" else "jar"

  private fun wirePluginYmlInputs(
      project: Project,
      extension: PropelExtension,
      task: PluginYmlGenerateTask,
  ) {
    task.pluginName.set(extension.pluginName)
    task.mainClass.set(extension.mainClass)
    task.projectVersion.set(project.provider { project.version.toString() })
    task.apiVersion.set(extension.apiVersion)
    task.load.set(extension.load)
    task.pluginDescription.set(extension.description)
    task.authors.set(extension.authors)
    task.website.set(extension.website)
    task.depend.set(extension.depend)
    task.softDepend.set(extension.softDepend)

    val objects = project.objects
    task.commands.set(
        project.provider {
          extension.commands.map { cmd ->
            objects.newInstance(CommandInput::class.java).apply {
              commandName.set(cmd.name)
              description.set(cmd.description)
              usage.set(cmd.usage)
              aliases.set(cmd.aliases)
              permission.set(cmd.permission)
            }
          }
        }
    )
    task.permissions.set(
        project.provider {
          extension.permissions.map { perm ->
            objects.newInstance(PermissionInput::class.java).apply {
              permissionName.set(perm.name)
              default.set(perm.default)
              description.set(perm.description)
              children.set(perm.children)
            }
          }
        }
    )
  }

  private fun wireMetadataInputs(
      project: Project,
      extension: PropelExtension,
      task: MetadataTask,
  ) {
    task.pluginName.set(extension.pluginName)
    task.mainClass.set(extension.mainClass)
    task.apiVersion.set(extension.apiVersion)
    task.projectVersion.set(project.provider { project.version.toString() })
    task.load.set(extension.load)
    task.depend.set(extension.depend)
    task.softDepend.set(extension.softDepend)
    task.projectDirectory.set(project.layout.projectDirectory)
    task.outputDir.set(project.layout.buildDirectory.dir("propel"))

    // Plain providers and unbuilt collections on purpose: a mapped task output would make
    // propelMetadataFast build the jar it exists to skip.
    task.jarPath.set(
        project.provider {
          val jar = project.tasks.named(deployableJarTask(project), Jar::class.java).get()
          jar.archiveFile.get().asFile.relativeTo(project.projectDir).invariantSeparatorsPath
        }
    )
    val output = mainSourceSet(project).output
    task.classesDirs.from(project.provider { output.classesDirs.files })
    task.resourcesDir.set(
        project.layout.dir(project.provider { checkNotNull(output.resourcesDir) })
    )
    task.runtimeClasspath.from(filesOf(project, JavaPlugin.RUNTIME_CLASSPATH_CONFIGURATION_NAME))
    // The session sends these files to the server, so a sibling project's jar has to be there.
    task.dependsOn(task.runtimeClasspath)
    task.rootDirectory.set(project.rootDir)
    for (classpath in CLASSPATHS) {
      task.libraries.from(
          filesOf(project, classpath) { view ->
            view.componentFilter { it !is ProjectComponentIdentifier }
          }
      )
    }
  }

  private fun filesOf(
      project: Project,
      classpath: String,
      narrow: (ArtifactView.ViewConfiguration) -> Unit = {},
  ): Provider<FileCollection> =
      project.configurations.named(classpath).map { configuration ->
        configuration.incoming
            .artifactView {
              // A dependency that does not resolve is the compile's error to report.
              it.lenient(true)
              narrow(it)
            }
            .files
      }

  /**
   * Declares the jar Mojang-mapped, so Paper 1.20.5+ skips its load-time remap. That keeps loads
   * fast and keeps loaded bytecode byte-identical to the build output, which the instant tier's
   * loaded-CRC verification depends on in native mode. `withType` covers shadowJar (it extends
   * Jar).
   *
   * Gated, because the attribute is a **claim about the bytecode** and it rides into whatever the
   * project publishes. `propel dev init` applies this plugin to any project it is pointed at, so
   * stamping unconditionally would mislabel a Spigot-mapped or reobf'd jar: Paper would skip a
   * remap the jar actually needs and NMS calls would fail at runtime, in the user's release build
   * too. Only a project compiling against paper-api is known Mojang-mapped, and paperweight-userdev
   * manages the attribute itself.
   */
  private fun configureMappingsNamespace(project: Project) {
    if (project.plugins.hasPlugin("io.papermc.paperweight.userdev")) return
    if (detectPaperApiVersion(project) == null) return
    project.tasks.withType(Jar::class.java).configureEach { jar ->
      jar.manifest.attributes["paperweight-mappings-namespace"] = "mojang"
    }
  }

  /**
   * The Paper API minor version (`1.21.4-R0.1-SNAPSHOT` → `1.21`) this project compiles against, or
   * null when it declares none.
   *
   * `allDependencies` rather than `dependencies`: the latter holds only what was declared
   * *directly* on a configuration and does not traverse `extendsFrom`, so a `java-library` project
   * declaring paper-api via `api`/`compileOnlyApi` would read as no-Paper-at-all. That silently
   * costs the mappings stamp (Paper then remaps the jar at load and the instant lane refuses every
   * patch as baseline drift) as well as the [PropelExtension.apiVersion] default. The named
   * `api`/`compileOnlyApi` entries are belt and braces for the configurations that carry the
   * declaration before resolution.
   */
  private fun detectPaperApiVersion(project: Project): String? =
      listOf("compileOnly", "compileOnlyApi", "api", "implementation", "compileClasspath")
          .asSequence()
          .mapNotNull { project.configurations.findByName(it) }
          .flatMap { it.allDependencies }
          .filter { it.group == "io.papermc.paper" && it.name == "paper-api" }
          .mapNotNull { it.version }
          .firstNotNullOfOrNull { API_VERSION.find(it)?.value }

  private companion object {
    const val GROUP = "propel"
    const val GENERATE_TASK = "propelGeneratePluginYml"
    const val METADATA_TASK = "propelMetadata"
    const val METADATA_FAST_TASK = "propelMetadataFast"
    val API_VERSION = Regex("""^\d+\.\d+""")
    val CLASSPATHS =
        listOf(
            JavaPlugin.COMPILE_CLASSPATH_CONFIGURATION_NAME,
            JavaPlugin.RUNTIME_CLASSPATH_CONFIGURATION_NAME,
        )
  }
}
