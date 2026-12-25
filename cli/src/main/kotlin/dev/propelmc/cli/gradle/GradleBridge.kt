package dev.propelmc.cli.gradle

import dev.propelmc.cli.ui.TerminalUI
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.io.PrintStream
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

sealed class MetadataResult {
  data class Success(val metadata: ProjectMetadata) : MetadataResult()

  /** The project here makes no Java classes, or has no descriptor of a plugin with them. */
  object NoPlugin : MetadataResult()

  /** The build failed. [reason] is what the user has been shown of it, line by line. */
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
    private const val METADATA_FILE = "build/propel/metadata.json"
    private const val INIT_SCRIPT = ".propel/propel-dev.init.gradle"

    /** What the builds leave in `.propel`, by their names there. */
    val FILES = listOf(INIT_SCRIPT, BuildErrors.LOG_FILE).map { File(it).name }

    private const val MIB = 1L shl 20

    /** The path of the build's root project. */
    private const val ROOT = ":"
    private val SETTINGS = listOf("settings.gradle.kts", "settings.gradle")

    /** `/distributions/gradle-9.4.1-bin.zip`, of a mirror too. */
    private val DISTRIBUTION = Regex("""/gradle-([^/]+)-(?:bin|all)\.zip$""")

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
   * Says that Gradle itself is downloaded, as it is for the first build with a version, and how far
   * it is.
   */
  internal fun onDownload(event: ProgressEvent) {
    val uri = (event.descriptor as? FileDownloadOperationDescriptor)?.uri ?: return
    val version = DISTRIBUTION.find(uri.path.orEmpty())?.groupValues?.get(1) ?: return
    when (event) {
      is StartEvent -> ui.status("The first build downloads Gradle $version")
      is StatusEvent ->
          if (event.total > 0) {
            ui.spinSubstatus("${event.progress / MIB} of ${event.total / MIB} MiB")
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

  private fun run(taskName: String, output: OutputStream) {
    val began = System.currentTimeMillis()
    val tasks = ConcurrentHashMap.newKeySet<String>()
    try {
      connect()
          .newBuild()
          .forTasks(taskName)
          .addArguments("--init-script", initScript().path)
          .addProgressListener(::onDownload, OperationType.FILE_DOWNLOAD)
          .addProgressListener({ tasks += taskOf(it) }, OperationType.TASK)
          .setStandardOutput(output)
          .setStandardError(output)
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
  open fun metadata(): MetadataResult {
    val result = runMetadataTask("propelMetadata")
    val jar = result.metadataOrNull?.jarPath ?: return result
    if (projectDir.resolve(jar).isFile) return result
    val problem = "The build made no $jar. The task that makes it may be turned off"
    ui.buildError("Gradle", null, problem)
    return MetadataResult.TaskFailed(listOf(problem))
  }

  /** The same without the plugin's own jar. The jars of sibling projects it needs are made. */
  open fun metadataFast(): MetadataResult = runMetadataTask("propelMetadataFast")

  /** What the last build of this project said, if that can still be read. Never runs Gradle. */
  fun lastMetadata(): ProjectMetadata? =
      try {
        File(projectDir, METADATA_FILE).takeIf { it.isFile }?.let(ProjectMetadata::read)
      } catch (_: IOException) {
        null // From a build that was cut short, or its results are gone.
      }

  private fun runMetadataTask(taskName: String): MetadataResult {
    if (jdk == BuildJdk.Choice.Missing) {
      ui.buildError("Java", null, BuildJdk.MISSING)
      return MetadataResult.TaskFailed(listOf(BuildJdk.MISSING))
    }
    // Both streams in one, as a terminal would show them.
    val output = ByteArrayOutputStream()
    val began = System.currentTimeMillis()
    return try {
      run(taskName, output)
      val file = File(projectDir, METADATA_FILE)
      val metadata = ProjectMetadata.read(file)
      metadata?.addNameTo(file)
      metadata?.let { learnLibraries(it.localJars, began) }
      metadata?.let(MetadataResult::Success) ?: MetadataResult.NoPlugin
    } catch (_: BuildCancelledException) {
      MetadataResult.TaskFailed()
    } catch (e: GradleConnectionException) {
      val cause = rootCauseMessage(e)
      if (isTaskNotFoundMessage(cause, taskName) || isTaskNotFoundMessage(e.message, taskName)) {
        MetadataResult.NoPlugin
      } else {
        MetadataResult.TaskFailed(BuildErrors(projectDir, output.toString()).show(ui, cause))
      }
    } catch (e: IOException) {
      ui.buildError("Build", null, e.message.orEmpty())
      MetadataResult.TaskFailed(listOf(e.message.orEmpty()))
    } finally {
      keepLog(output)
    }
  }

  /** For whoever wants to read all that the last build said. */
  private fun keepLog(output: ByteArrayOutputStream) {
    try {
      File(projectDir, BuildErrors.LOG_FILE).writeBytes(output.toByteArray())
    } catch (_: IOException) {
      // The session can do without.
    }
  }

  /**
   * Where the script is that has Gradle say where everything is. In the project, as Gradle's
   * configuration cache goes by its path.
   */
  private fun initScript(): File {
    val script = File(projectDir, INIT_SCRIPT)
    val content =
        checkNotNull(javaClass.getResourceAsStream("/propel-dev.init.gradle")) {
          "this build of propel-dev lacks its init script"
        }
    script.parentFile.mkdirs()
    script.writeBytes(content.use { it.readBytes() })
    return script
  }

  override fun close() = doClose()

  /** Hook for subclasses (test fakes) to override without dealing with `final override fun`. */
  protected open fun doClose() {
    connection?.close()
    connection = null
    directories = null
  }
}
