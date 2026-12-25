package dev.propelmc.cli.gradle

import com.google.gson.Gson
import com.google.gson.JsonParseException
import com.google.gson.reflect.TypeToken
import dev.propelmc.cli.config.PluginDescriptor
import dev.propelmc.cli.ui.TerminalUI
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.io.PrintStream
import java.net.URLDecoder
import java.util.concurrent.ConcurrentHashMap
import org.gradle.tooling.BuildCancelledException
import org.gradle.tooling.CancellationTokenSource
import org.gradle.tooling.ConfigurableLauncher
import org.gradle.tooling.GradleConnectionException
import org.gradle.tooling.GradleConnector
import org.gradle.tooling.ProjectConnection
import org.gradle.tooling.events.FinishEvent
import org.gradle.tooling.events.OperationType
import org.gradle.tooling.events.ProgressEvent
import org.gradle.tooling.events.StartEvent
import org.gradle.tooling.events.StatusEvent
import org.gradle.tooling.events.download.FileDownloadOperationDescriptor
import org.gradle.tooling.events.task.TaskOperationDescriptor
import org.gradle.tooling.model.gradle.GradleBuild

/** A build's `metadata.json`, written by the Gradle plugin's `propelMetadata*` tasks. */
data class ProjectMetadata(
    /** The deployable jar, relative to the project directory, with `/` separators. */
    val jarPath: String,
    val paperApiVersion: String,
    val mainClass: String,
    val pluginName: String,
    val projectDir: String,
    val version: String,
    val classesDir: String = "",
    val classesDirs: List<String> = emptyList(),
    val resourcesDir: String = "",
    val runtimeClasspath: List<String> = emptyList(),
    /** The jars that the build takes from the project's own directories. */
    val localJars: List<String> = emptyList(),
    val depend: List<String> = emptyList(),
    val softdepend: List<String> = emptyList(),
    val loadbefore: List<String> = emptyList(),
    val provides: List<String> = emptyList(),
    val load: String = "POSTWORLD",
    /** The `PluginBootstrap` class of a Paper plugin, or empty. */
    val bootstrapper: String = "",
    /** Whether the project ships a `paper-plugin.yml`. */
    val paperPlugin: Boolean = false,
    val apiVersion: String = "",
) {
  val effectiveClassesDirs: List<String>
    get() =
        classesDirs.takeIf { it.isNotEmpty() }
            ?: listOfNotNull(classesDir.takeIf { it.isNotEmpty() })

  /** What it is to the other plugins of its server. */
  val descriptor: PluginDescriptor
    get() =
        PluginDescriptor(
            name = PluginDescriptor.nameOf(pluginName),
            provides = provides.map(PluginDescriptor::nameOf),
            depend = depend.map(PluginDescriptor::nameOf),
            softdepend = softdepend.map(PluginDescriptor::nameOf),
            loadbefore = loadbefore.map(PluginDescriptor::nameOf),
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
}

sealed class MetadataResult {
  data class Success(val metadata: ProjectMetadata) : MetadataResult()

  /** The `propelMetadata` task does not exist: the `dev.propelmc` Gradle plugin is not applied. */
  object PluginNotApplied : MetadataResult()

  /**
   * `propelMetadata` exists but its task chain failed (e.g., a compile error in user source).
   * [reason] is what the user has been shown of it, line by line.
   */
  data class TaskFailed(val reason: List<String> = emptyList()) : MetadataResult()

  val metadataOrNull: ProjectMetadata?
    get() = (this as? Success)?.metadata
}

/**
 * Another project of the same Gradle build that has a part in building the plugin, or something
 * else that the server takes. [builtSince] is when the first build began that it was seen in: what
 * is older than that is in what came of it. With [onlyScripts], it is a project whose scripts can
 * change what others build, but nothing is made of its sources.
 */
data class SiblingProject(val dir: File, val builtSince: Long, val onlyScripts: Boolean = false)

/**
 * A directory of the project with jars that the build uses. [builtSince] is when the first build
 * began that used one: what is older than that is in what came of it.
 */
data class LocalLibraries(val dir: File, val builtSince: Long)

internal data class CompileError(val file: String, val line: Int, val message: String)

open class GradleBridge
internal constructor(
    private val projectDir: File,
    private val ui: TerminalUI,
    chooseJdk: () -> BuildJdk.Choice,
) : AutoCloseable {
  constructor(
      projectDir: File,
      ui: TerminalUI,
  ) : this(projectDir, ui, { BuildJdk(projectDir).choose() })

  companion object {
    private const val MAX_DISPLAYED_ERRORS = 5
    private const val MAX_FALLBACK_LINES = 10
    private const val METADATA_FILE = "build/propel/metadata.json"
    private const val MB = 1_000_000

    /** The path of the build's root project. */
    private const val ROOT = ":"
    private val SETTINGS = listOf("settings.gradle.kts", "settings.gradle")

    /** `/distributions/gradle-9.4.1-bin.zip`, of a mirror too. */
    private val DISTRIBUTION = Regex("""/gradle-([^/]+)-(?:bin|all)\.zip$""")

    /** javac: `/path/Main.java:42: error: cannot find symbol`. */
    private val JAVAC_ERROR = Regex("""^\s*(.+\.java):(\d+): error: (.+)$""", RegexOption.MULTILINE)

    /** kotlinc: `e: file:///path/Main.kt:15:7 Unresolved reference 'foo'.` */
    private val KOTLINC_ERROR =
        Regex("""^\s*e: file://(.+\.kts?):(\d+):\d+:? (.+)$""", RegexOption.MULTILINE)

    /**
     * The compile errors in a build's output, in order and each once: Gradle prints them under the
     * failed task and again, indented, under "What went wrong".
     */
    internal fun compileErrors(output: String): List<CompileError> {
      val javac = JAVAC_ERROR.findAll(output).map { it to it.groupValues[1] }
      val kotlinc = KOTLINC_ERROR.findAll(output).map { it to uriPath(it.groupValues[1]) }
      return (javac + kotlinc)
          .sortedBy { (match, _) -> match.range.first }
          .map { (match, file) ->
            val (_, line, message) = match.destructured
            CompileError(file, line.toInt(), message.trim())
          }
          .distinct()
          .toList()
    }

    /** The file a `file://` URI's path names: percent-encoded, and `/C:/…` on Windows. */
    private fun uriPath(encoded: String): String {
      val windowsDrive = encoded.drop(2).startsWith(":/")
      val path = if (windowsDrive) encoded.drop(1) else encoded
      return try {
        // URLDecoder would turn a literal `+` into a space.
        URLDecoder.decode(path.replace("+", "%2B"), Charsets.UTF_8)
      } catch (_: IllegalArgumentException) {
        path
      }
    }

    /**
     * True if [message] is a Gradle "task does not exist" error for [task]. Factored out so the
     * specific wordings (which can drift across Gradle versions) are covered by unit tests — if
     * Gradle changes its message, the tests break loudly instead of silently routing a missing-task
     * error down the generic task-failed path.
     */
    internal fun isTaskNotFoundMessage(message: String?, task: String): Boolean {
      if (message == null) return false
      return message.contains("Task '$task' not found") ||
          message.contains("Cannot locate tasks that match '$task'") ||
          message.contains("Task '$task' is ambiguous") ||
          message.contains("task '$task' not found", ignoreCase = true)
    }
  }

  private var connection: ProjectConnection? = null
  @Volatile private var cancellation: CancellationTokenSource? = null

  /** Where each project of the build is, by its path. Null until somebody has to know. */
  private var directories: Map<String, File>? = null

  /**
   * The projects that had a part in the builds so far, and those above them, by their directories.
   */
  private val involved = mutableMapOf<File, SiblingProject>()

  /**
   * The other projects whose files make a difference: those that had a part in the builds so far,
   * and for their scripts those above them. Whoever leaves the build stays, as that is no reason to
   * tell of its files. After a build that got to no task, all the others are there for their
   * scripts as well, since one of those has to be put right. Any thread may read it.
   */
  @Volatile
  open var siblings: List<SiblingProject> = emptyList()
    protected set

  /** Where the builds so far have found jars in the project itself. Any thread may read it. */
  @Volatile
  open var localLibraries: List<LocalLibraries> = emptyList()
    protected set

  /** What Gradle runs on: decided once, as it is the same for every build of a session. */
  private val jdk by lazy(chooseJdk)

  /**
   * Says that Gradle itself is downloaded, as it is for the first build with the version that the
   * project's wrapper names, and how far it is.
   */
  internal fun onDownload(event: ProgressEvent) {
    val uri = (event.descriptor as? FileDownloadOperationDescriptor)?.uri ?: return
    val version = DISTRIBUTION.find(uri.path.orEmpty())?.groupValues?.get(1) ?: return
    when (event) {
      is StartEvent ->
          ui.status("The first build downloads Gradle $version, which this project uses")
      is StatusEvent ->
          if (event.total > 0) {
            ui.spinSubstatus("${event.progress / MB} of ${event.total / MB} MB")
          }
      is FinishEvent -> ui.spinSubstatus("starting Gradle $version")
    }
  }

  private fun connect(): ProjectConnection {
    if (connection == null) {
      connection = GradleConnector.newConnector().forProjectDirectory(projectDir).connect()
    }
    return connection!!
  }

  /**
   * Stops the build that another thread waits for, if there is one. It ends without an error
   * message: whoever cancels it knows. Without this, [close] would wait for the build to finish. An
   * interrupt of the waiting thread does the same, and is passed on.
   */
  open fun cancel() {
    cancellation?.cancel()
  }

  private fun run(taskName: String, stdout: OutputStream, stderr: OutputStream) {
    val began = System.currentTimeMillis()
    val tasks = ConcurrentHashMap.newKeySet<String>()
    try {
      connect()
          .newBuild()
          .forTasks(taskName)
          .addProgressListener(::onDownload, OperationType.FILE_DOWNLOAD)
          .addProgressListener({ tasks += taskOf(it) }, OperationType.TASK)
          .setStandardOutput(stdout)
          .setStandardError(stderr)
          .performing { it.run() }
    } catch (e: GradleConnectionException) {
      // What is wrong may be in another project than this one, and is put right there.
      if (e !is BuildCancelledException) learnSiblings(tasks, began)
      throw e
    }
    learnSiblings(tasks, began)
  }

  private fun taskOf(event: ProgressEvent) =
      listOfNotNull((event.descriptor as? TaskOperationDescriptor)?.taskPath)

  /**
   * Remembers whose [tasks] were part of a build that [began] then. Gradle tells of those that had
   * nothing to do as well.
   */
  private fun learnSiblings(tasks: Set<String>, began: Long) {
    if (tasks.isEmpty()) {
      val others = scriptDirectories().map { SiblingProject(it, began, onlyScripts = true) }
      siblings = merged(others + involved.values)
      return
    }
    val parts = tasks.mapTo(mutableSetOf()) { it.substringBeforeLast(':').ifEmpty { ROOT } }
    // Their scripts can be about everything below them, as those of the root usually are.
    val above = parts.flatMapTo(mutableSetOf(), ::projectsAbove) - parts
    // The root alone is this one, as it is this one that was built.
    if (parts.size + above.size > 1) {
      val dirs = directories ?: readDirectories()?.also { directories = it } ?: return
      // An included build's projects are not found, as their paths are none of this build's.
      val seen =
          above.mapNotNull(dirs::get).map { SiblingProject(it, began, onlyScripts = true) } +
              parts.mapNotNull(dirs::get).map { SiblingProject(it, began) }
      merged(seen + involved.values).associateByTo(involved) { it.dir }
    }
    siblings = involved.values.sortedBy { it.dir }
  }

  /** Remembers where the [jars] are that a build used which [began] then. */
  private fun learnLibraries(jars: List<String>, began: Long) {
    val dirs = jars.map { File(it).parentFile }.distinct().map(::asSeenFromHere).toSortedSet()
    val known = localLibraries.map { it.dir }.toSet()
    localLibraries += (dirs - known).map { LocalLibraries(it, began) }
  }

  /** [projects] but this one, each once: as the one that was seen first, but for its sources. */
  private fun merged(projects: List<SiblingProject>): List<SiblingProject> =
      projects
          .filter { it.dir != projectDir.normalize() }
          .groupBy { it.dir }
          .map { (_, same) ->
            val withSources = same.filterNot { it.onlyScripts }
            withSources.ifEmpty { same }.minBy { it.builtSince }
          }
          .sortedBy { it.dir }

  /** `:libs` and the root for `:libs:api`. */
  private fun projectsAbove(path: String): List<String> =
      generateSequence(path) { it.substringBeforeLast(':', "").ifEmpty { null } }.drop(1).toList() +
          ROOT

  /**
   * Where the scripts are that a build runs before its tasks: in every project, or if not even the
   * settings can be read, in the directories up to the one that has them.
   */
  private fun scriptDirectories(): Collection<File> {
    readDirectories()?.let {
      return it.values
    }
    val here = generateSequence(projectDir.absoluteFile.normalize()) { it.parentFile }.toList()
    val root = here.indexOfFirst { dir -> SETTINGS.any { File(dir, it).isFile } }
    return here.take(root + 1)
  }

  /**
   * Where every project of the build is, by its path. Runs no script but the settings. Null when
   * that fails, and the next build asks again.
   */
  private fun readDirectories(): Map<String, File>? =
      try {
        val projects = connect().model(GradleBuild::class.java).performing { it.get() }.projects
        projects.associate { it.path to asSeenFromHere(it.projectDirectory) }
      } catch (_: GradleConnectionException) {
        null
      }

  /**
   * [dir] by way of this project's directory as the session has it, so that both are told in the
   * same way where a link leads to them. Not where the link is to this project alone.
   */
  private fun asSeenFromHere(dir: File): File {
    val real = dir.canonicalFile
    val seen = projectDir.resolve(real.relativeToOrSelf(projectDir.canonicalFile)).normalize()
    return seen.takeIf { it.canonicalFile == real } ?: real
  }

  /** Has Gradle do [work], for as long as nobody cancels it, on the JDK of every other build. */
  private fun <T : ConfigurableLauncher<T>, R> T.performing(work: (T) -> R): R {
    val source = GradleConnector.newCancellationTokenSource()
    cancellation = source
    // The Tooling API prints the address and a row of dots when it downloads Gradle, right into the
    // spinner. The build's own output goes to the streams given.
    val screen = System.out
    System.setOut(PrintStream(OutputStream.nullOutputStream()))
    try {
      (jdk as? BuildJdk.Choice.Home)?.let { setJavaHome(it.path.toFile()) }
      return work(withCancellationToken(source.token()))
    } catch (
        @Suppress("TooGenericExceptionCaught") // The Tooling API wraps an interrupt, or passes it
        // on although it declares none, and goes on building either way.
        e: Exception) {
      if (
          !Thread.interrupted() && generateSequence<Throwable>(e) { it.cause }.none(::isInterrupt)
      ) {
        throw e
      }
      source.cancel()
      throw InterruptedException().initCause(e)
    } finally {
      System.setOut(screen)
      cancellation = null
    }
  }

  private fun isInterrupt(cause: Throwable) = cause is InterruptedException

  /**
   * Walks [e]'s cause chain to find the deepest non-null message. The Tooling API wraps every
   * failure in a generic `GradleConnectionException` whose message always references the
   * distribution URL ("Could not execute build using connection to Gradle distribution …"),
   * regardless of the actual cause. Walking the chain surfaces the real error (compile error,
   * missing task, configuration failure) instead of the misleading wrapper. Falls back to the outer
   * message if every cause is null.
   */
  private fun rootCauseMessage(e: Throwable): String {
    var root: Throwable = e
    while (root.cause != null && root.cause !== root) root = root.cause!!
    return root.message?.lines()?.firstOrNull { it.isNotBlank() } ?: e.message ?: "unknown error"
  }

  /** Compiles, makes the deployable jar, and says where everything is. */
  open fun metadata(): MetadataResult = runMetadataTask("propelMetadata")

  /** The same without the plugin's own jar. The jars of sibling projects it needs are made. */
  open fun metadataFast(): MetadataResult = runMetadataTask("propelMetadataFast")

  /** What the last build of this project said, if that can still be read. Never runs Gradle. */
  fun lastMetadata(): ProjectMetadata? =
      try {
        File(projectDir, METADATA_FILE).takeIf { it.isFile }?.let(::parseMetadataFile)
      } catch (_: IOException) {
        null
      } catch (_: JsonParseException) {
        null // From a build that was cut short.
      }

  private fun runMetadataTask(taskName: String): MetadataResult {
    if (jdk == BuildJdk.Choice.Missing) {
      ui.buildError("Java", null, BuildJdk.MISSING)
      return MetadataResult.TaskFailed(listOf(BuildJdk.MISSING))
    }
    val stdout = ByteArrayOutputStream()
    val stderr = ByteArrayOutputStream()
    val began = System.currentTimeMillis()
    return try {
      run(taskName, stdout, stderr)

      val metadataFile = File(projectDir, METADATA_FILE)
      if (!metadataFile.exists()) {
        val problem = "Metadata file not produced at $METADATA_FILE"
        ui.status(problem)
        return MetadataResult.TaskFailed(listOf(problem))
      }

      parseMetadataFile(metadataFile)?.let {
        learnLibraries(it.localJars, began)
        MetadataResult.Success(it)
      } ?: MetadataResult.TaskFailed()
    } catch (_: BuildCancelledException) {
      MetadataResult.TaskFailed()
    } catch (e: GradleConnectionException) {
      val rootMsg = rootCauseMessage(e)
      // "no propelMetadata task" means the gradle plugin isn't applied (caller hint: dev init);
      // any other gradle failure here is typically a compile error — recoverable by editing source.
      if (isTaskNotFoundMessage(rootMsg, taskName) || isTaskNotFoundMessage(e.message, taskName)) {
        return MetadataResult.PluginNotApplied
      }

      // Render compile errors so the user sees "MyPlugin.java:9: error: ';' expected"; the caller
      // frames the headline ("Build failed" with duration).
      val output = stderr.toString() + stdout.toString()
      MetadataResult.TaskFailed(showBuildErrors(output))
    }
  }

  /** Internal for the golden test that locks in the real on-disk metadata.json shape. */
  internal fun parseMetadataFile(metadataFile: File): ProjectMetadata? {
    val type = object : TypeToken<Map<String, Any>>() {}.type
    val map: Map<String, Any> = Gson().fromJson(metadataFile.readText(), type) ?: return null
    return ProjectMetadata(
        jarPath = map["jarPath"] as? String ?: return null,
        paperApiVersion = map.str("paperApiVersion", "unknown"),
        mainClass = map.str("mainClass", "unknown"),
        // As the server calls it, and the directory of its data.
        pluginName = PluginDescriptor.nameOf(map.str("pluginName", "unknown")),
        projectDir = map.str("projectDir", this.projectDir.absolutePath),
        version = map.str("version", "unknown"),
        classesDir = map.str("classesDir", ""),
        classesDirs = map.strList("classesDirs"),
        resourcesDir = map.str("resourcesDir", ""),
        runtimeClasspath = map.strList("runtimeClasspath"),
        localJars = map.strList("localJars"),
        depend = map.strList("depend"),
        softdepend = map.strList("softdepend"),
        provides = map.strList("provides"),
        loadbefore = map.strList("loadbefore"),
        load = map.str("load", "POSTWORLD"),
        bootstrapper = map.str("bootstrapper", ""),
        paperPlugin = map["paperPlugin"] as? Boolean ?: false,
        apiVersion = map.str("apiVersion", ""),
    )
  }

  private fun Map<String, Any>.str(key: String, default: String): String =
      this[key] as? String ?: default

  private fun Map<String, Any>.strList(key: String): List<String> =
      (this[key] as? List<*>)?.filterIsInstance<String>() ?: emptyList()

  /** Answers what it has shown, without what it looks like. */
  private fun showBuildErrors(output: String): List<String> {
    val errors = compileErrors(output)
    if (errors.isEmpty()) {
      val tail =
          output
              .lines()
              .filter { it.isNotBlank() && !it.startsWith(">") && !it.startsWith("*") }
              .takeLast(MAX_FALLBACK_LINES)
      if (tail.isNotEmpty()) ui.buildError("Build output", null, tail.joinToString("\n"))
      return tail
    }
    val shown =
        errors.take(MAX_DISPLAYED_ERRORS).map { error ->
          val file = displayPath(error.file)
          ui.buildError(file, error.line, error.message)
          "$file:${error.line}: ${error.message}"
        }
    if (errors.size <= MAX_DISPLAYED_ERRORS) return shown
    val more = "... and ${errors.size - MAX_DISPLAYED_ERRORS} more errors"
    ui.status(more)
    return shown + more
  }

  /** A file of this project by its path in it, any other as the compiler named it. */
  private fun displayPath(file: String): String {
    val path = File(file)
    return listOf(projectDir.absoluteFile.normalize(), projectDir.canonicalFile)
        .firstOrNull { path.startsWith(it) }
        ?.let { path.relativeTo(it).invariantSeparatorsPath } ?: file
  }

  override fun close() = doClose()

  /** Hook for subclasses (test fakes) to override without dealing with `final override fun`. */
  protected open fun doClose() {
    connection?.close()
    connection = null
    directories = null
  }
}
