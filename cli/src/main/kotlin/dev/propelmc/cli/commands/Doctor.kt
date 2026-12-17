package dev.propelmc.cli.commands

import com.google.gson.GsonBuilder
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import dev.propelmc.cli.config.PropelToml
import dev.propelmc.cli.config.PropelTomlException
import dev.propelmc.cli.config.PropelTomlReader
import dev.propelmc.cli.gradle.BuildJdk
import dev.propelmc.cli.server.EmbeddedJars
import dev.propelmc.cli.ui.TerminalUI
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.jar.JarInputStream

/**
 * `propel-dev --doctor [--json]`: whether this installation of Propel Dev can work. `propel doctor`
 * runs it with `--json` for a module installed with `"doctor": true`, and shows its checks among
 * its own. **Mirrors `module()` in `src/commands/doctor.rs` of `propelmc/propel`**: the answer is
 * `{"checks": [{id, title, status, summary, fix?, detail?}]}`, with `status` one of `pass`, `warn`,
 * `fail` and `skip`, and `fix` a command for the user. It exits with 1 when a check failed.
 *
 * It asks no runtime: `propel doctor` checks that itself, and must not wake it.
 */
internal class Doctor(
    private val projectDir: File,
    private val runtime: JavaRuntime = JavaRuntime.current(),
    private val embedded: () -> EmbeddedJars = EmbeddedJars::load,
    private val buildJdk: () -> BuildJdk.Choice = { BuildJdk(projectDir).choose() },
) {
  enum class Status {
    PASS,
    WARN,
    FAIL,
    SKIP,
  }

  class Check(
      val id: String,
      val title: String,
      val status: Status,
      val summary: String,
      val fix: String? = null,
      val detail: String? = null,
  )

  /** The JVM this program runs on, and where it was meant to run. */
  class JavaRuntime(
      val version: Runtime.Version,
      val home: Path,
      /** The runtime that came with this installation, or null outside one. */
      val bundled: Path?,
      /** Which of [MODULES] this JVM has. */
      val hasModule: (String) -> Boolean,
  ) {
    companion object {
      /** The modules the bundled runtime is linked from, as the build has them. */
      val MODULES: List<String> by lazy {
        checkNotNull(Doctor::class.java.getResourceAsStream("/runtime-modules.txt")) {
              "runtime-modules.txt is missing from this build of propel-dev"
            }
            .bufferedReader()
            .useLines { lines -> lines.map { it.trim() }.filter { it.isNotEmpty() }.toList() }
      }

      fun current(): JavaRuntime =
          JavaRuntime(
              Runtime.version(),
              Path.of(System.getProperty("java.home")),
              bundledRuntime(),
              hasModule = { ModuleLayer.boot().findModule(it).isPresent },
          )

      /** `runtime/` beside the `lib/` that holds this program's jar, as in a release archive. */
      private fun bundledRuntime(): Path? =
          try {
            val jar = Path.of(Doctor::class.java.protectionDomain.codeSource.location.toURI())
            jar.parent?.parent?.resolve("runtime")?.takeIf {
              jar.parent.fileName.toString() == "lib"
            }
          } catch (@Suppress("TooGenericExceptionCaught") _: Exception) {
            null // Not from a jar on this file system: no installation either.
          }
    }
  }

  fun checks(): List<Check> = listOfNotNull(java(), jars(), jdk(), recipe())

  /** Prints [checks] and says how it ends: 1 when one failed. */
  fun run(ui: TerminalUI, json: Boolean, out: (String) -> Unit): Int {
    val checks = checks()
    if (json) {
      out(toJson(checks))
    } else {
      ui.block {
        checks.forEach { show(it) }
        blank()
        if (checks.none { it.status == Status.FAIL }) success("Propel Dev is ready")
        else error("Propel Dev has a problem")
      }
      ui.endView()
    }
    return if (checks.any { it.status == Status.FAIL }) 1 else 0
  }

  private fun TerminalUI.show(check: Check) {
    val line = "${check.title}: ${check.summary}"
    when (check.status) {
      Status.PASS -> success(line)
      Status.WARN -> warning(line)
      Status.FAIL -> error(line)
      Status.SKIP -> status(line)
    }
    if (check.status == Status.WARN || check.status == Status.FAIL) check.fix?.let(::status)
    check.detail?.lines()?.forEach(::status)
  }

  // ── Checks ──────────────────────────────────────────────────────────

  private fun java(): Check {
    val version = runtime.version
    val missing = JavaRuntime.MODULES.filterNot(runtime.hasModule)
    val where = if (isBundled()) "bundled Java $version" else "Java $version at ${runtime.home}"
    return when {
      version.feature() < MIN_JAVA ->
          Check(
              JAVA,
              JAVA_TITLE,
              Status.FAIL,
              "$where: Propel Dev needs $MIN_JAVA or later",
              REINSTALL,
          )
      missing.isNotEmpty() ->
          Check(
              JAVA,
              JAVA_TITLE,
              Status.FAIL,
              "$where lacks ${missing.joinToString()}",
              REINSTALL,
          )
      runtime.bundled != null && Files.isDirectory(runtime.bundled) && !isBundled() ->
          Check(
              JAVA,
              JAVA_TITLE,
              Status.WARN,
              "$where, not the one bundled in ${runtime.bundled}",
              "Start Propel Dev as 'propel dev'",
          )
      else -> Check(JAVA, JAVA_TITLE, Status.PASS, where)
    }
  }

  private fun isBundled(): Boolean =
      runtime.bundled?.let { bundled ->
        try {
          Files.isSameFile(bundled, runtime.home)
        } catch (_: IOException) {
          false
        }
      } ?: false

  private fun jars(): Check {
    val problem =
        try {
          val jars = embedded()
          listOfNotNull(
                  problemOf("the companion", jars.companion) { it.contains(PLUGIN_YML) },
                  problemOf("the agent", jars.agent) { _ -> true },
              )
              .joinToString("; ")
              .ifEmpty { null }
        } catch (e: IllegalStateException) {
          e.message
        } catch (e: IOException) {
          "they cannot be read: ${e.message}"
        }
    return if (problem == null) {
      Check(JARS, JARS_TITLE, Status.PASS, "the companion plugin and the agent are readable")
    } else Check(JARS, JARS_TITLE, Status.FAIL, problem, REINSTALL)
  }

  /** What is wrong with the jar [bytes], or null; [isComplete] looks at its entries' names. */
  private fun problemOf(
      name: String,
      bytes: ByteArray,
      isComplete: (Set<String>) -> Boolean,
  ): String? {
    val entries = mutableSetOf<String>()
    JarInputStream(ByteArrayInputStream(bytes)).use { jar ->
      while (true) entries += (jar.nextJarEntry ?: break).name
    }
    return when {
      entries.isEmpty() -> "$name is no jar"
      !isComplete(entries) -> "$name is incomplete"
      else -> null
    }
  }

  private fun jdk(): Check =
      when (val choice = buildJdk()) {
        is BuildJdk.Choice.Default -> Check(JDK, JDK_TITLE, Status.PASS, choice.source)
        is BuildJdk.Choice.Home ->
            Check(JDK, JDK_TITLE, Status.PASS, "${choice.path} (${choice.source})")
        is BuildJdk.Choice.Missing ->
            Check(
                JDK,
                JDK_TITLE,
                Status.WARN,
                "no JDK found",
                "Install a JDK (17 or later), or set JAVA_HOME: Gradle needs one to build the plugin",
            )
      }

  /** Only in a project: a Gradle build, or a directory with a `propel.toml`. */
  private fun recipe(): Check? {
    val file = File(projectDir, PropelToml.FILE_NAME)
    if (!file.isFile) {
      if (GRADLE_FILES.none { File(projectDir, it).isFile }) return null
      return Check(
          RECIPE,
          RECIPE_TITLE,
          Status.SKIP,
          "this project has none: 'propel dev init' writes one",
      )
    }
    return try {
      val recipe = checkNotNull(PropelTomlReader.readProject(projectDir)) { "it is there" }
      Check(RECIPE, RECIPE_TITLE, Status.PASS, "valid, for ${recipe.server.type}")
    } catch (e: PropelTomlException) {
      Check(
          RECIPE,
          RECIPE_TITLE,
          Status.FAIL,
          e.headline,
          "Correct ${PropelToml.FILE_NAME}",
          e.problems.joinToString("\n").ifEmpty { null },
      )
    } catch (e: IOException) {
      Check(RECIPE, RECIPE_TITLE, Status.FAIL, "it cannot be read: ${e.message}")
    }
  }

  companion object {
    const val MIN_JAVA = 21
    const val REINSTALL = "propel update dev"

    private const val JAVA = "java"
    private const val JAVA_TITLE = "Java runtime"
    private const val JARS = "jars"
    private const val JARS_TITLE = "Companion and agent"
    private const val JDK = "jdk"
    private const val JDK_TITLE = "JDK for Gradle"
    private const val RECIPE = "recipe"
    private const val RECIPE_TITLE = "propel.toml"
    private const val PLUGIN_YML = "plugin.yml"
    private val GRADLE_FILES =
        listOf("build.gradle.kts", "build.gradle", "settings.gradle.kts", "settings.gradle")

    private val gson = GsonBuilder().disableHtmlEscaping().create()

    /** `{"checks": [...]}`, as `propel doctor` reads it. */
    fun toJson(checks: List<Check>): String {
      val rows = JsonArray()
      checks.forEach { check ->
        rows.add(
            JsonObject().apply {
              addProperty("id", check.id)
              addProperty("title", check.title)
              addProperty("status", check.status.name.lowercase())
              addProperty("summary", check.summary)
              check.fix?.let { addProperty("fix", it) }
              check.detail?.let { addProperty("detail", it) }
            }
        )
      }
      return gson.toJson(JsonObject().apply { add("checks", rows) })
    }
  }
}
