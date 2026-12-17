package dev.propelmc.cli.gradle

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.Properties
import java.util.concurrent.TimeUnit

/**
 * The JDK that Gradle builds the user's plugin with. The Tooling API starts Gradle's daemon on the
 * JVM it runs in unless it is told another, and Propel Dev's own is the runtime bundled with it,
 * which has only what Propel Dev needs: no compiler, and not what Gradle and Groovy take. So where
 * this JVM is no JDK, one is looked for, as `gradlew` would find it.
 */
internal class BuildJdk(
    private val projectDir: File,
    private val env: (String) -> String? = System::getenv,
    private val osName: String = System.getProperty("os.name", ""),
    /** Whether this JVM can run Gradle and compile: it has the compiler's module. */
    private val isJdk: Boolean = ModuleLayer.boot().findModule("jdk.compiler").isPresent,
    private val javaHome: Path = Path.of(System.getProperty("java.home")),
    private val macJavaHome: () -> String? = ::askMacOs,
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
                ?: variable("JAVA_HOME")?.let(Path::of)?.takeIf(::isHome)?.let {
                  Choice.Home(it, "JAVA_HOME")
                }
                ?: onPath()?.let { Choice.Home(it, "java on the PATH") }
                ?: macOs()?.let { Choice.Home(it, "/usr/libexec/java_home") }
                ?: Choice.Missing
      }

  /** What macOS says is its Java, on a Mac. */
  private fun macOs(): Path? =
      if (!osName.startsWith("Mac", ignoreCase = true)) null
      else macJavaHome()?.let(Path::of)?.takeIf(::isHome)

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
          if (file.isFile) file.inputStream().use(::load)
        } catch (_: IOException) {
          // One that cannot be read names no JVM.
        } catch (_: IllegalArgumentException) {
          // Nor one with a broken escape.
        }
      }

  private fun onPath(): Path? =
      variable("PATH")
          ?.split(File.pathSeparatorChar)
          ?.asSequence()
          ?.filter { it.isNotBlank() }
          ?.map { Path.of(it.trim().removeSurrounding("\"")).resolve(java) }
          ?.filter { it.isAbsolute && Files.isExecutable(it) }
          ?.mapNotNull {
            try {
              it.toRealPath().parent?.parent
            } catch (_: IOException) {
              null
            }
          }
          ?.firstOrNull(::isHome)

  /** A Java installation, not a stub such as macOS has in `/usr/bin`. */
  private fun isHome(home: Path): Boolean =
      Files.isExecutable(home.resolve("bin").resolve(java)) &&
          Files.isRegularFile(home.resolve("release"))

  private val java = if (osName.startsWith("Windows", ignoreCase = true)) "java.exe" else "java"

  private fun variable(name: String): String? = env(name)?.takeIf { it.isNotBlank() }

  companion object {
    const val DAEMON_JVM = "gradle/gradle-daemon-jvm.properties"
    private const val PROPERTIES = "gradle.properties"
    private const val JAVA_HOME_PROPERTY = "org.gradle.java.home"
    private const val ASK_TIMEOUT_S = 10L

    /** What will be said when there is none. */
    const val MISSING =
        "Gradle needs a JDK to build the plugin: install one (17 or later), or set JAVA_HOME"

    private fun askMacOs(): String? =
        try {
          val process =
              ProcessBuilder("/usr/libexec/java_home")
                  .redirectError(ProcessBuilder.Redirect.DISCARD)
                  .start()
          val out = process.inputStream.bufferedReader().readText().trim()
          if (process.waitFor(ASK_TIMEOUT_S, TimeUnit.SECONDS) && process.exitValue() == 0) out
          else null
        } catch (_: IOException) {
          null
        }
  }
}
