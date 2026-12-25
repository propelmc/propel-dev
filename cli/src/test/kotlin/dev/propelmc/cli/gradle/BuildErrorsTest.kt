package dev.propelmc.cli.gradle

import dev.propelmc.cli.ui.RecordingTerminal
import dev.propelmc.cli.ui.TerminalUI
import dev.propelmc.cli.ui.assertEmittedInOrder
import java.io.File
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class BuildErrorsTest {

  private fun fixture(name: String): String =
      checkNotNull(javaClass.getResource("/fixtures/$name")) { "no fixture $name" }.readText()

  // ── Compile errors ────────────────────────────────────────────────
  // The fixtures are the stderr of real failed builds: Gradle 9.4.1, Kotlin 2.3.20, Java 21.

  @Test
  fun `parses real kotlinc output`() {
    val file = "/private/tmp/kc/src/main/kotlin/com/example/Main.kt"
    assertEquals(
        listOf(
            CompileError(file, 4, "Unresolved reference 'foo'."),
            CompileError(
                file,
                6,
                "Initializer type mismatch: expected 'Int', actual 'String'.",
            ),
        ),
        BuildErrors.compileErrors(fixture("gradle-kotlinc-errors.txt")),
    )
  }

  @Test
  fun `parses real javac output, whose errors Gradle prints twice`() {
    val file = "/private/tmp/kc/src/main/java/com/example/Main.java"
    assertEquals(
        listOf(
            CompileError(file, 4, "incompatible types: String cannot be converted to int"),
            CompileError(file, 5, "cannot find symbol"),
        ),
        BuildErrors.compileErrors(fixture("gradle-javac-errors.txt")),
    )
  }

  @Test
  fun `errors of both compilers come out in the order they were printed`() {
    val output =
        "e: file:///p/A.kt:1:2 first\n/p/B.java:3: error: second\ne: file:///p/C.kt:5:6 third"
    assertEquals(
        listOf("first", "second", "third"),
        BuildErrors.compileErrors(output).map { it.message },
    )
  }

  @Test
  fun `a kotlinc path is percent-decoded and a javac path is taken as it is`() {
    fun fileOf(line: String) = BuildErrors.compileErrors(line).single().file

    assertEquals("/p/my plugin/A+B é.kt", fileOf("e: file:///p/my%20plugin/A+B%20%C3%A9.kt:1:2 x"))
    assertEquals("/p/100%/A.kt", fileOf("e: file:///p/100%/A.kt:1:2 x"))
    assertEquals("/p/my%20plugin/A.java", fileOf("/p/my%20plugin/A.java:1: error: x"))
  }

  @Test
  fun `Windows paths keep their drive`() {
    fun fileOf(line: String) = BuildErrors.compileErrors(line).single().file

    assertEquals("C:/work/Main.kt", fileOf("e: file:///C:/work/Main.kt:1:2 x"))
    assertEquals("C:\\work\\Main.java", fileOf("C:\\work\\Main.java:10: error: ';' expected"))
  }

  @Test
  fun `warnings and progress lines are no errors`() {
    val output =
        """
        > Task :compileKotlin FAILED
        w: file:///p/A.kt:5:1 deprecated API
        /p/Foo.java:5: warning: deprecated API
        BUILD FAILED in 2s
        3 actionable tasks: 1 executed, 2 up-to-date
        * What went wrong:
        """
            .trimIndent()
    assertEquals(emptyList<CompileError>(), BuildErrors.compileErrors(output))
  }

  // ── Any other reason ──────────────────────────────────────────────

  private val unresolved =
      """
      > Task :compileJava FAILED

      FAILURE: Build failed with an exception.

      * Where:
      Build file '/p/build.gradle.kts' line: 5

      * What went wrong:
      Execution failed for task ':compileJava'.
      > Could not resolve all files for configuration ':compileClasspath'.
         > Could not find com.example:bank:1.0.

           Required by:
               root project 'shop'

      * Try:
      > Run with --info to get more log output.

      BUILD FAILED in 2s
      1 actionable task: 1 executed
      """
          .trimIndent()

  @Test
  fun `without a compile error, it is what Gradle says went wrong`() {
    assertEquals(
        listOf(
            "Build file '/p/build.gradle.kts' line: 5",
            "Execution failed for task ':compileJava'.",
            "> Could not resolve all files for configuration ':compileClasspath'.",
            "   > Could not find com.example:bank:1.0.",
            "     Required by:",
            "         root project 'shop'",
        ),
        BuildErrors.whatWentWrong(unresolved),
    )
  }

  @Test
  fun `each of several failures has its reason`() {
    val output =
        """
        FAILURE: Build completed with 2 failures.

        1: Task failed with an exception.
        -----------
        * What went wrong:
        first

        * Try:
        > Run with --info
        ==============================================================================

        2: Task failed with an exception.
        -----------
        * What went wrong:
        second
        ==============================================================================

        BUILD FAILED in 1s
        """
            .trimIndent()
    assertEquals(listOf("first", "second"), BuildErrors.whatWentWrong(output))
  }

  private fun shown(output: String): Pair<List<String>, RecordingTerminal> {
    val terminal = RecordingTerminal()
    return BuildErrors(File("/p"), output).show(TerminalUI(terminal), "the cause") to terminal
  }

  @Test
  fun `a reason is not cut off by what the build printed before it, and the log is named`() {
    val (reason, terminal) = shown("noise\n".repeat(50) + unresolved + "\nnoise".repeat(50))
    assertEquals(BuildErrors.whatWentWrong(unresolved), reason)
    terminal.assertEmittedInOrder("Could not find", "The whole output: .propel/build.log")
  }

  @Test
  fun `a long reason ends somewhere, as the log has the rest`() {
    val (reason, _) = shown("* What went wrong:\n" + "line\n".repeat(50))
    assertEquals(List(20) { "line" } + "...", reason)
  }

  @Test
  fun `where Gradle said nothing, there is the cause`() {
    assertEquals(listOf("the cause"), shown("").first)
  }

  @Test
  fun `compile errors come with the log's name as well`() {
    val (reason, terminal) = shown("/p/src/Shop.java:1: error: ';' expected\n$unresolved")
    assertEquals(listOf("src/Shop.java:1: ';' expected"), reason)
    terminal.assertEmittedInOrder("';' expected", "The whole output: .propel/build.log")
  }
}
