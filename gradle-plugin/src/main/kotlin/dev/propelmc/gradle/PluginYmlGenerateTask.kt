package dev.propelmc.gradle

import java.io.File
import org.gradle.api.DefaultTask
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.MapProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.Nested
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.TaskAction
import org.gradle.work.DisableCachingByDefault

@DisableCachingByDefault(because = "Fast task, not worth caching")
abstract class PluginYmlGenerateTask : DefaultTask() {
  @get:Input abstract val pluginName: Property<String>
  @get:Input @get:Optional abstract val mainClass: Property<String>
  @get:Input abstract val projectVersion: Property<String>
  @get:Input @get:Optional abstract val apiVersion: Property<String>
  @get:Input @get:Optional abstract val load: Property<String>
  @get:Input @get:Optional abstract val pluginDescription: Property<String>
  @get:Input @get:Optional abstract val authors: ListProperty<String>
  @get:Input @get:Optional abstract val website: Property<String>
  @get:Input @get:Optional abstract val depend: ListProperty<String>
  @get:Input @get:Optional abstract val softDepend: ListProperty<String>
  @get:Nested abstract val commands: ListProperty<CommandInput>
  @get:Nested abstract val permissions: ListProperty<PermissionInput>

  @get:OutputDirectory abstract val outputDir: DirectoryProperty

  @TaskAction
  fun generate() {
    check(mainClass.isPresent) {
      "Propel: mainClass must be set in the propel { } block, or the project must have its own " +
          "plugin.yml or paper-plugin.yml."
    }

    val lines = buildList {
      field(0, "name", pluginName.get())
      field(0, "main", mainClass.get())
      field(0, "version", projectVersion.get())
      field(0, "api-version", apiVersion.orNull)
      field(0, "load", load.orNull)
      field(0, "description", pluginDescription.orNull)
      list(0, "authors", authors.get())
      field(0, "website", website.orNull)
      list(0, "depend", depend.get())
      list(0, "softdepend", softDepend.get())
      commandSection(commands.get())
      permissionSection(permissions.get())
    }

    File(outputDir.get().asFile, PluginDescriptor.PLUGIN_YML)
        .writeText(lines.joinToString("\n", postfix = "\n"))
    logger.info("Propel: generated plugin.yml")
  }

  private fun MutableList<String>.commandSection(commands: List<CommandInput>) {
    if (commands.isEmpty()) return
    add("commands:")
    for (command in commands) {
      add("  ${yamlScalar(command.commandName.get())}:")
      field(2, "description", command.description.orNull)
      field(2, "usage", command.usage.orNull)
      list(2, "aliases", command.aliases.get())
      field(2, "permission", command.permission.orNull)
    }
  }

  private fun MutableList<String>.permissionSection(permissions: List<PermissionInput>) {
    if (permissions.isEmpty()) return
    add("permissions:")
    for (permission in permissions) {
      add("  ${yamlScalar(permission.permissionName.get())}:")
      // `default` is the string `op`/`not op` or a real boolean; Bukkit reads both forms.
      permission.default.orNull?.let { add("    default: $it") }
      field(2, "description", permission.description.orNull)
      val children = permission.children.get()
      if (children.isNotEmpty()) {
        add("    children:")
        for ((child, value) in children) add("      ${yamlScalar(child)}: $value")
      }
    }
  }

  private fun MutableList<String>.field(depth: Int, key: String, value: String?) {
    if (value != null) add("${"  ".repeat(depth)}$key: ${yamlScalar(value)}")
  }

  private fun MutableList<String>.list(depth: Int, key: String, values: List<String>) {
    if (values.isEmpty()) return
    add("${"  ".repeat(depth)}$key: [${values.joinToString(", ") { yamlScalar(it) }}]")
  }
}

interface CommandInput {
  @get:Input val commandName: Property<String>
  @get:Input @get:Optional val description: Property<String>
  @get:Input @get:Optional val usage: Property<String>
  @get:Input val aliases: ListProperty<String>
  @get:Input @get:Optional val permission: Property<String>
}

interface PermissionInput {
  @get:Input val permissionName: Property<String>
  @get:Input @get:Optional val default: Property<String>
  @get:Input @get:Optional val description: Property<String>
  @get:Input val children: MapProperty<String, Boolean>
}
