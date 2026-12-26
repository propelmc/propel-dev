package dev.propelmc.cli.session

import dev.propelmc.cli.Versions
import dev.propelmc.cli.commands.CleanCommand
import dev.propelmc.cli.commands.StarterRecipe
import dev.propelmc.cli.commands.withEula
import dev.propelmc.cli.config.DevSpec
import dev.propelmc.cli.config.ProjectJars
import dev.propelmc.cli.config.PropelToml
import dev.propelmc.cli.config.PropelTomlException
import dev.propelmc.cli.config.PropelTomlReader
import dev.propelmc.cli.config.ServerSource
import dev.propelmc.cli.config.isOwnPlugin
import dev.propelmc.cli.gradle.ProjectMetadata
import dev.propelmc.cli.propel.Blob
import dev.propelmc.cli.watch.FileStamp
import dev.propelmc.cli.watch.FileWatcher
import dev.propelmc.cli.watch.WatchRoots
import java.io.File
import java.io.IOException

/**
 * Remembers that somebody has accepted the Minecraft EULA for a project without a `propel.toml`,
 * where `eula = true` would say so.
 */
internal object EulaRecord {
  private const val FILE = "eula"
  private const val ACCEPTED = "accepted"

  fun isAccepted(projectDir: File): Boolean =
      try {
        file(projectDir).readText().trim() == ACCEPTED
      } catch (_: IOException) {
        false
      }

  fun accept(projectDir: File) {
    val file = file(projectDir)
    file.parentFile.mkdirs()
    file.writeText("$ACCEPTED\n")
  }

  private fun file(projectDir: File) = File(projectDir, "${CleanCommand.STATE_DIR}/$FILE")
}

/**
 * The recipe the session runs: the project's `propel.toml`, or the one that `propel dev init` would
 * write, as long as there is none.
 */
internal class ProjectRecipe(
    private val projectDir: File,
    private val initial: PropelToml?,
    /** Whether the user has accepted the Minecraft EULA for the session, whatever the file says. */
    private val isAccepted: Boolean = false,
    private val read: (File) -> PropelToml? = PropelTomlReader::readProject,
) {
  /** What the file says, or null without one. Any thread may read it. */
  @Volatile
  var declared: PropelToml? = initial
    private set

  /**
   * Whether [declared] may not be what the file says, whatever has been saved since: after a
   * [reload] that failed, and before the first one, as the file was read before anybody watched it.
   */
  var mustReload = true
    private set

  /** The plugin under development, once a build has told. Its own jars are nobody's change. */
  private var plugin: ProjectMetadata? = null

  private val recipeItself = WatchRoots.recipeFilesOf(projectDir).map(FileWatcher::pathOf).toSet()

  /** [stamp] is null for one that does not exist. */
  private data class ServerFile(val file: File, val stamp: FileStamp?)

  /** What the last [reload] found, by the path that the watcher reports each file by. */
  private var known = serverFiles()

  /** What builds have changed since then, as [built] found it. Null for a file that is gone. */
  private val made = mutableMapOf<String, ServerFile?>()

  /** What builds took out of a directory of plugins, of which the watcher has yet to tell. */
  private val removed = mutableSetOf<String>()
  private val ownJars = mutableSetOf<String>()

  /** What was in each jar of [Sorted.ofPlugin] when it last changed. */
  private val contents = mutableMapOf<String, String>()

  /**
   * Reads the file again. Throws a [PropelTomlException] and keeps the recipe as it was when Propel
   * would refuse it, or when the EULA is no longer accepted.
   */
  fun reload() {
    mustReload = true
    // Before it is read, as somebody may save it right after.
    val asRead = serverFiles().filterKeys(recipeItself::contains)
    val recipe = read(projectDir)?.let { if (isAccepted) it.withEula() else it }
    if (recipe?.server?.eula == false) {
      throw PropelTomlException(
          PropelToml.FILE_NAME,
          listOf("server.eula: the Minecraft EULA is not accepted"),
      )
    }
    if (recipe == null && !isAccepted && !EulaRecord.isAccepted(projectDir)) {
      throw PropelTomlException(
          PropelToml.FILE_NAME,
          listOf("the file is gone, and with it the accepted Minecraft EULA"),
      )
    }
    declared = recipe
    known = serverFiles() + asRead
    made.clear()
    noteOwnJars(known)
    mustReload = false
  }

  /** What the server's files have come to in a build, each by its path. */
  class Built(
      /**
       * Those that are other ones than at the last [reload]. No news to [sort] from now on: whoever
       * asks takes them along, or asks again after the next build.
       */
      val forServer: Set<String>,
      /**
       * Those that have changed since the build before, and are in no `build` directory. Somebody
       * may have saved them while this one ran, which then has seen the old ones or the new ones.
       */
      val savedMeanwhile: Set<String>,
  )

  /**
   * For whoever has just run a build, which may have made some of the server's files, such as the
   * jar of a sibling project: what has become of all of them. Not of `propel.toml` and its lock,
   * which no build makes. [metadata] is what the build said, if it came to that.
   */
  fun built(metadata: ProjectMetadata?): Built {
    val before = plugin
    if (metadata != null) plugin = metadata
    if (before?.pluginName != plugin?.pluginName || before?.jarPath != plugin?.jarPath) {
      noteOwnJars(known)
    }
    val now = serverFiles()
    noteOwnJars(now)
    val changed = (now.keys + known.keys - ownJars - recipeItself).filter { now[it] != known[it] }
    val saved = changed.filter { path ->
      val isNews = path !in made || made[path] != now[path]
      isNews && !isBuildOutput((now[path] ?: known.getValue(path)).file)
    }
    changed.associateWithTo(made, now::get)
    removed += changed - now.keys
    return Built(changed.toSet(), saved.toSet())
  }

  private fun isBuildOutput(file: File): Boolean {
    val directory = file.relativeToOrSelf(projectDir).parentFile ?: return false
    return "build" in directory.invariantSeparatorsPath.split('/')
  }

  /** What a batch of changes is about. */
  class Sorted(
      /** The files that the server is made from and that are other ones than it knows. */
      val ofServer: List<String>,
      /** The files that are none of the server's: the plugin's sources and its build. */
      val ofPlugin: List<String>,
  ) {
    val changesServer = ofServer.isNotEmpty()

    /** All that a round is for. */
    val news: Set<String> = (ofPlugin + ofServer).toSet()
  }

  /**
   * Sorts the changed [paths]. The project's own jar counts for nothing, as the session makes it.
   * One that is gone from a directory of plugins counts like any other change. A library that is
   * written again as it was counts for nothing either: a build may fetch it each time that it runs.
   */
  fun sort(paths: Collection<String>): Sorted {
    val now = serverFiles()
    val (ofServer, ofPlugin) =
        paths.partition { it in now || it in known || it in ownJars || it in removed }
    noteOwnJars(now.filterKeys { it in ofServer })
    val news = ofServer.filter {
      it !in ownJars && now[it] != known[it] && !(it in made && now[it] == made[it])
    }
    return Sorted(news, ofPlugin.filterNot(::isSameJar))
  }

  private fun isSameJar(path: String): Boolean {
    if (!path.endsWith(".jar", ignoreCase = true)) return false
    val content =
        try {
          Blob.of(File(path).toPath()).sha256
        } catch (_: IOException) {
          "gone"
        }
    return contents.put(path, content) == content
  }

  private fun noteOwnJars(files: Map<String, ServerFile>) {
    val plugin = plugin ?: return
    val jars = ProjectJars(projectDir)
    ownJars +=
        files
            .filterValues {
              val path = it.file.relativeToOrSelf(projectDir).invariantSeparatorsPath
              jars.isOwnPlugin(path, plugin)
            }
            .keys
  }

  private fun serverFiles(): Map<String, ServerFile> =
      WatchRoots.ofServer(projectDir, declared).associate {
        FileWatcher.pathOf(it) to ServerFile(it, FileStamp.of(it))
      }

  fun effective(metadata: ProjectMetadata): PropelToml =
      declared
          ?: StarterRecipe.recipe(
              ServerSource.Managed(paperOf(metadata) ?: Versions.PAPER_UNNAMED),
              eula = true,
          )

  /**
   * Whether `[dev]` has another port or mode than as the session began, which goes by that. Its
   * `keep_data` counts from the next server on.
   */
  val hasOtherDev: Boolean
    get() = portAndMode(declared) != portAndMode(initial)

  private fun portAndMode(recipe: PropelToml?) =
      (recipe?.dev ?: DevSpec()).copy(keepData = emptyList())

  /** Whether nothing says for which Paper the plugin is, so that [effective] has the default. */
  fun isGuess(metadata: ProjectMetadata) = declared == null && paperOf(metadata) == null

  /** What the build has found, as it knows better than its files do. */
  private fun paperOf(metadata: ProjectMetadata) =
      metadata.paperVersion.ifEmpty { StarterRecipe.versionOf(projectDir, metadata) }
}
