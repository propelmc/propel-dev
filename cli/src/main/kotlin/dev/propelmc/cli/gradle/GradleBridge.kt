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
import org.gradle.tooling.BuildCancelledException
import org.gradle.tooling.CancellationTokenSource
import org.gradle.tooling.GradleConnectionException
import org.gradle.tooling.GradleConnector
import org.gradle.tooling.ProjectConnection
import org.gradle.tooling.events.FinishEvent
import org.gradle.tooling.events.OperationType
import org.gradle.tooling.events.ProgressEvent
import org.gradle.tooling.events.StartEvent
import org.gradle.tooling.events.StatusEvent
import org.gradle.tooling.events.download.FileDownloadOperationDescriptor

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
   * Per-error detail has already been surfaced via the build output.
   */
  object TaskFailed : MetadataResult()

  val metadataOrNull: ProjectMetadata?
    get() = (this as? Success)?.metadata
}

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
    val source = GradleConnector.newCancellationTokenSource()
    cancellation = source
    // The Tooling API prints the address and a row of dots when it downloads Gradle, right into the
    // spinner. The build's own output goes to the streams given.
    val screen = System.out
    System.setOut(PrintStream(OutputStream.nullOutputStream()))
    try {
      connect()
          .newBuild()
          .apply { (jdk as? BuildJdk.Choice.Home)?.let { setJavaHome(it.path.toFile()) } }
          .forTasks(taskName)
          .withCancellationToken(source.token())
          .addProgressListener(::onDownload, OperationType.FILE_DOWNLOAD)
          .setStandardOutput(stdout)
          .setStandardError(stderr)
          .run()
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
      return MetadataResult.TaskFailed
    }
    val stdout = ByteArrayOutputStream()
    val stderr = ByteArrayOutputStream()
    return try {
      run(taskName, stdout, stderr)

      val metadataFile = File(projectDir, METADATA_FILE)
      if (!metadataFile.exists()) {
        ui.status("Metadata file not produced at $METADATA_FILE")
        return MetadataResult.TaskFailed
      }

      parseMetadataFile(metadataFile)?.let { MetadataResult.Success(it) }
          ?: MetadataResult.TaskFailed
    } catch (_: BuildCancelledException) {
      MetadataResult.TaskFailed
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
      showBuildErrors(output)
      MetadataResult.TaskFailed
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

  private fun showBuildErrors(output: String) {
    val errors = compileErrors(output)
    if (errors.isEmpty()) {
      val tail =
          output
              .lines()
              .filter { it.isNotBlank() && !it.startsWith(">") && !it.startsWith("*") }
              .takeLast(MAX_FALLBACK_LINES)
              .joinToString("\n")
      if (tail.isNotBlank()) ui.buildError("Build output", null, tail)
      return
    }
    for (error in errors.take(MAX_DISPLAYED_ERRORS)) {
      ui.buildError(displayPath(error.file), error.line, error.message)
    }
    if (errors.size > MAX_DISPLAYED_ERRORS) {
      ui.status("... and ${errors.size - MAX_DISPLAYED_ERRORS} more errors")
    }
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
  }
}
