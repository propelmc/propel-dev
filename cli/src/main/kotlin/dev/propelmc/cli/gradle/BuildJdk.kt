package dev.propelmc.cli.gradle

import dev.propelmc.cli.util.Platform
import dev.propelmc.cli.util.Processes
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.Properties

/**
 * The JDK that Gradle builds the user's plugin with. The Tooling API starts Gradle's daemon on the
 * JVM it runs in unless it is told another, and Propel Dev's own is the runtime bundled with it,
 * which has only what Propel Dev needs: no compiler, and not what Gradle and Groovy take. So where
 * this JVM is no JDK, one is looked for, as `gradlew` would find it, and never this JVM itself.
 *
 * "No JDK" is `jdk.compiler` missing ([isJdk]), which `runtime-modules.txt` must therefore never
 * list.
 */
internal class BuildJdk(
    private val projectDir: File,
    private val env: (String) -> String? = System::getenv,
    private val osName: String = System.getProperty("os.name", ""),
    /** Whether this JVM can run Gradle and compile: it has the compiler's module. */
    private val isJdk: Boolean = ModuleLayer.boot().findModule("jdk.compiler").isPresent,
    private val javaHome: Path = Path.of(System.getProperty("java.home")),
    private val macJavaHome: () -> String? = { askMacOs() },
) {
  /** What [choose] came to. [source] says where it was found, for people. */
  sealed interface Choice {
    /** Gradle's own way: this JVM, or what the build's `gradle.properties` names. */
    class Default(val source: String) : Choice

    class Home(val path: Path, val source: String) : Choice

    /** None anywhere: no plugin can be built. */
    data object Missing : Choice
  }

  fun choose(): Choice =
      when {
        isJdk -> Choice.Default("this JVM, $javaHome")
        else ->
            pinnedBy()?.let(Choice::Default)
                ?: variable("JAVA_HOME")?.let(::pathOf)?.takeIf(::isHome)?.let {
                  Choice.Home(it, "JAVA_HOME")
                }
                ?: onPath()?.let { Choice.Home(it, "java on the PATH") }
                ?: macOs()?.let { Choice.Home(it, JAVA_HOME_TOOL) }
                ?: Choice.Missing
      }

  /** What macOS says is its Java, on a Mac. */
  private fun macOs(): Path? =
      if (!osName.startsWith("Mac", ignoreCase = true)) null
      else macJavaHome()?.let(::pathOf)?.takeIf(::isHome)

  /** The file that tells Gradle itself which JVM to run on, if there is one. */
  private fun pinnedBy(): String? {
    if (File(projectDir, DAEMON_JVM).isFile) return DAEMON_JVM
    val userHome =
        variable("GRADLE_USER_HOME")?.let(::File)
            ?: variable("HOME")?.let { File(it, ".gradle") }
            ?: File(System.getProperty("user.home"), ".gradle")
    return listOf(File(projectDir, PROPERTIES), File(userHome, PROPERTIES))
        .firstOrNull { properties(it).containsKey(JAVA_HOME_PROPERTY) }
        ?.path
  }

  private fun properties(file: File): Properties =
      Properties().apply {
        try {
          file.inputStream().use(::load)
        } catch (_: IOException) {
          // One that is not there or cannot be read names no JVM.
        } catch (_: IllegalArgumentException) {
          // Nor one with a broken escape.
        }
      }

  private fun onPath(): Path? =
      Platform.onPath(variable("PATH"), java, isWindows)
          .filter { Files.isExecutable(it) }
          .mapNotNull {
            try {
              it.toRealPath().parent?.parent
            } catch (_: IOException) {
              null
            }
          }
          .firstOrNull(::isHome)

  /**
   * A Java installation that Gradle runs on: not a stub such as macOS has in `/usr/bin`, not this
   * runtime, which is no JDK, and of [MIN_GRADLE_JAVA] or later.
   */
  private fun isHome(home: Path): Boolean =
      Files.isExecutable(home.resolve("bin").resolve(java)) &&
          !isSameFile(home, javaHome) &&
          (featureOf(home.resolve("release")) ?: -1) >= MIN_GRADLE_JAVA

  private fun isSameFile(a: Path, b: Path): Boolean =
      try {
        Files.isSameFile(a, b)
      } catch (_: IOException) {
        false
      }

  /** A JDK's `release` says `JAVA_VERSION="21.0.5"`, or `"1.8.0_402"` for Java 8. */
  private fun featureOf(release: Path): Int? {
    val version =
        properties(release.toFile()).getProperty("JAVA_VERSION")?.trim('"')?.removePrefix("1.")
            ?: return null
    return version.takeWhile(Char::isDigit).toIntOrNull()
  }

  private val isWindows = osName.startsWith("Windows", ignoreCase = true)
  private val java = if (isWindows) "java.exe" else "java"

  /** A quoted `JAVA_HOME`, as Windows users write them, is the path inside the quotes. */
  private fun pathOf(text: String): Path? = Platform.pathOf(text.trim().removeSurrounding("\""))

  private fun variable(name: String): String? = env(name)?.takeIf { it.isNotBlank() }

  companion object {
    const val DAEMON_JVM = "gradle/gradle-daemon-jvm.properties"
    private const val PROPERTIES = "gradle.properties"
    private const val JAVA_HOME_PROPERTY = "org.gradle.java.home"
    const val JAVA_HOME_TOOL = "/usr/libexec/java_home"

    /** Gradle 9 runs on nothing older. */
    const val MIN_GRADLE_JAVA = 17

    /** Well within the 10 s that `propel doctor` gives all of `--doctor`. */
    private const val ASK_TIMEOUT_MS = 3_000L

    /** What will be said when there is none. */
    const val MISSING =
        "Gradle needs a JDK to build the plugin: install one ($MIN_GRADLE_JAVA or later), or set " +
            "JAVA_HOME"

    /** What [command] (macOS's `java_home`) says is the Java home, or null. */
    internal fun askMacOs(command: List<String> = listOf(JAVA_HOME_TOOL)): String? =
        try {
          Processes.run(command, {}, ASK_TIMEOUT_MS)
              .takeIf { it.exitCode == 0 }
              ?.output
              ?.trim()
              ?.ifEmpty { null }
        } catch (_: IOException) {
          null
        }
  }
}
