package dev.propelmc.cli.testing

import com.github.ajalt.clikt.core.CliktError
import com.github.ajalt.clikt.testing.CliktCommandTestResult
import com.github.ajalt.clikt.testing.test
import dev.propelmc.cli.commands.PropelCommand
import dev.propelmc.cli.propel.PropelEnvironment
import dev.propelmc.cli.ui.FakeReader
import dev.propelmc.cli.ui.InteractivePrompts
import dev.propelmc.cli.ui.RecordingTerminal
import dev.propelmc.cli.ui.TerminalUI
import java.io.ByteArrayInputStream
import java.io.File
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.io.TempDir

/**
 * Shared fixture for command visual-regression tests. Consolidates the boilerplate that every
 * `*CommandRenderTest` file used to duplicate:
 *
 * - `@TempDir` allocation + a lazy [canonicalTempDir] that side-steps the macOS `/var →
 *   /private/var` symlink (necessary whenever a test asserts paths the command derived from its own
 *   `user.dir`).
 * - `user.dir` save/restore around each test so a command's `File(System.getProperty("user.dir"))`
 *   resolves to the temp dir, and `user.home` likewise: what a command writes must not depend on
 *   the machine's own `~/.m2`.
 * - `System.in` save/restore so tests that script stdin via [stubStdin] don't leak into siblings.
 * - A [newUi] factory that wires a [RecordingTerminal] to a [TerminalUI], and a [newPrompts]
 *   factory for tests that construct their own command instances.
 */
abstract class RenderTestBase {

  @TempDir protected lateinit var tempDir: File

  /**
   * Canonicalized [tempDir]. JUnit's `@TempDir` on macOS hands out paths under `/var/folders/...`,
   * which is a symlink to `/private/var/folders/...`. Commands that call
   * `File(System.getProperty("user.dir"))` and then resolve relative paths against it end up in the
   * canonical form, so path-equality assertions against the raw `tempDir` fail. Always use this.
   */
  protected val canonicalTempDir: File by lazy { tempDir.canonicalFile }

  @TempDir protected lateinit var home: File

  private lateinit var originalUserDir: String
  private lateinit var originalUserHome: String
  private val originalStdin = System.`in`

  @BeforeEach
  fun setUpRenderTestBase() {
    originalUserDir = System.getProperty("user.dir")
    System.setProperty("user.dir", canonicalTempDir.absolutePath)
    originalUserHome = System.getProperty("user.home")
    System.setProperty("user.home", home.absolutePath)
  }

  @AfterEach
  fun tearDownRenderTestBase() {
    System.setProperty("user.dir", originalUserDir)
    System.setProperty("user.home", originalUserHome)
    System.setIn(originalStdin)
  }

  /**
   * Returns a fresh `(TerminalUI, RecordingTerminal)` pair on which the user types [keys]. After
   * the last one the reader reports the end of input, which cancels a prompt.
   */
  protected fun newUi(
      keys: String = "",
      isTty: Boolean = true,
  ): Pair<TerminalUI, RecordingTerminal> {
    val terminal =
        RecordingTerminal(
            isTty = isTty,
            scriptedReader = FakeReader(keys.codePoints().toArray().toList()),
        )
    return TerminalUI(terminal) to terminal
  }

  /** Returns an [InteractivePrompts] wired to [terminal]. */
  protected fun newPrompts(terminal: RecordingTerminal): InteractivePrompts =
      InteractivePrompts(terminal)

  /**
   * Replaces `System.in` with a fixed input string. Restored automatically in
   * [tearDownRenderTestBase].
   */
  protected fun stubStdin(input: String) {
    System.setIn(ByteArrayInputStream(input.toByteArray()))
  }

  /** Runs the command as `main` would and returns the exit code. */
  internal fun PropelCommand.exitCode(vararg args: String): Int =
      try {
        parseArguments(args.toList())
        0
      } catch (e: CliktError) {
        e.statusCode
      }

  /** The same, with what it prints without a [TerminalUI]: its help, and failures in JSON. */
  internal fun PropelCommand.result(vararg args: String): CliktCommandTestResult =
      test(args.toList()) { parseArguments(it) }

  /** An environment with nothing but [variables] in it. */
  internal fun environmentOf(variables: Map<String, String> = emptyMap()) =
      PropelEnvironment(variables::get, "Linux")

  /** A file of the project the command runs in. */
  protected fun file(path: String): File = File(canonicalTempDir, path)

  protected fun write(path: String, text: String): File =
      file(path).apply {
        parentFile.mkdirs()
        writeText(text)
      }

  protected companion object {
    const val ENTER = "\r"
    const val DOWN = "\u001b[B"
    const val CTRL_C = "\u0003"
  }
}
