package dev.propelmc.cli.gradle

import com.google.gson.Gson
import com.google.gson.JsonParseException
import com.google.gson.JsonParser
import dev.propelmc.cli.config.PluginDescriptor
import java.io.File
import java.io.IOException

/** What the last build of a project came to: where its parts are, and which plugin it is. */
data class ProjectMetadata(
    /** The deployable jar, relative to the project directory, with `/` separators. */
    val jarPath: String,
    /** The Minecraft version of the server's API that it is compiled against, or empty. */
    val paperVersion: String,
    val mainClass: String,
    val pluginName: String,
    val version: String,
    val classesDirs: List<String> = emptyList(),
    val resourcesDir: String = "",
    val runtimeClasspath: List<String> = emptyList(),
    /** The libraries that Gradle has not found, without which it goes on. */
    val missingLibraries: List<String> = emptyList(),
    /** Whether paperweight also makes a jar with Spigot's names for Minecraft's classes. */
    val hasReobfJar: Boolean = false,
    /** The jars that the build takes from the project's own directories. */
    val localJars: List<String> = emptyList(),
    val depend: List<String> = emptyList(),
    val softdepend: List<String> = emptyList(),
    val loadbefore: List<String> = emptyList(),
    val provides: List<String> = emptyList(),
    /** `load: STARTUP`. */
    val startsEarly: Boolean = false,
    /** Whether the project ships a `paper-plugin.yml`. */
    val paperPlugin: Boolean = false,
    /** What the plugin's log lines begin with, if that is not its name. */
    val logPrefix: String? = null,
    /** [PluginDescriptor.keepData], which no build tells: the session adds it. */
    val keepData: List<String> = emptyList(),
) {
  /** What it is to the other plugins of its server. */
  val descriptor: PluginDescriptor
    get() =
        PluginDescriptor(
            name = pluginName,
            provides = provides,
            depend = depend,
            softdepend = softdepend,
            loadbefore = loadbefore,
            keepData = keepData,
        )

  /**
   * The packages the agent records loads for: the main class's own and its parent, so helpers in a
   * sibling package (`com.acme.util` beside `com.acme.plugin.Main`) are recorded too. Never a
   * one-segment parent (`com`), which would let half the runtime in. Empty, meaning every class,
   * when the main class is unknown or in the default package.
   */
  val recordedPackages: List<String>
    get() {
      val own = mainClass.substringBeforeLast('.', "")
      val parent = own.substringBeforeLast('.', "")
      return listOf(if (parent.contains('.')) parent else own).filter { it.isNotEmpty() }
    }

  /**
   * Adds which plugin it is to what the build has [written], where other tools of Propel's look.
   * The build itself cannot tell, as Gradle knows no YAML.
   */
  @Throws(IOException::class)
  internal fun addNameTo(written: File) {
    val build = JsonParser.parseString(written.readText()).asJsonObject
    build.addProperty("pluginName", pluginName)
    written.writeText(build.toString())
  }

  /** The file that the init script writes. Gson leaves null what is not there. */
  private class Written(
      val jarPath: String?,
      val version: String?,
      val serverApi: String?,
      val classesDirs: List<String>?,
      val resourcesDir: String?,
      val runtimeClasspath: List<String>?,
      val missing: List<String>?,
      val hasReobfJar: Boolean,
      val localJars: List<String>?,
  )

  companion object {
    /**
     * Reads what a build has [written], and the plugin's descriptor from the resources that it
     * made. Null when there is no descriptor.
     */
    @Throws(IOException::class)
    internal fun read(written: File): ProjectMetadata? {
      val build =
          try {
            Gson().fromJson(written.readText(), Written::class.java)
          } catch (e: JsonParseException) {
            throw IOException("${written.name} was cut short", e)
          }
      val resources = build?.resourcesDir ?: throw IOException("${written.name} says nothing")
      val plugin = PluginDescriptor.ofResources(File(resources)) ?: return null
      return ProjectMetadata(
          jarPath = build.jarPath.orEmpty(),
          paperVersion = PaperVersionDetector.versionIn(build.serverApi.orEmpty()).orEmpty(),
          mainClass = plugin.main.orEmpty(),
          pluginName = plugin.name,
          version = build.version.orEmpty(),
          classesDirs = build.classesDirs.orEmpty(),
          resourcesDir = resources,
          runtimeClasspath = build.runtimeClasspath.orEmpty(),
          missingLibraries = build.missing.orEmpty(),
          hasReobfJar = build.hasReobfJar,
          localJars = build.localJars.orEmpty(),
          depend = plugin.depend,
          softdepend = plugin.softdepend,
          loadbefore = plugin.loadbefore,
          provides = plugin.provides,
          startsEarly = plugin.startsEarly,
          paperPlugin = plugin.isPaperPlugin,
          logPrefix = plugin.prefix,
      )
    }
  }
}
