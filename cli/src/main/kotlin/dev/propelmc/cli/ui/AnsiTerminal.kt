package dev.propelmc.cli.ui

import dev.propelmc.cli.util.Platform
import java.io.IOError
import java.io.PrintStream
import org.jline.terminal.Attributes
import org.jline.terminal.Terminal as JlineTerminal
import org.jline.terminal.TerminalBuilder
import org.jline.utils.NonBlockingReader

/**
 * Production [Terminal] implementation — draws on `System.err`, reads from a lazily-built JLine
 * terminal. What programs read goes to what `System.out` is when this is made, so that a library's
 * own prints can be kept out of it ([dev.propelmc.cli.gradle.GradleBridge]).
 *
 * Exactly one instance exists in a running CLI process, constructed in `main` and threaded through
 * every command and helper. Single-writer by convention: [TerminalUI] and [InteractivePrompts] each
 * take their own lock before calling in.
 *
 * ### Raw mode
 *
 * [enterRawMode] saves the current attributes, enters JLine raw mode, then clears the `ISIG` local
 * flag so `Ctrl+C` / `Ctrl+\` arrive as raw bytes in the keystroke loop instead of terminating the
 * JVM via signal. The returned [AutoCloseable] restores the saved attributes on close. Safe to call
 * from anywhere on the main thread; nested entry is handled by callers (see
 * [InteractivePrompts.beginInteractiveView]).
 */
class AnsiTerminal : Terminal {
  companion object {
    /** Fallback column count if JLine can't report a real size (dumb terminal, pre-init, etc.). */
    private const val DEFAULT_WIDTH = 80
  }

  private val screen: PrintStream = System.err
  private val out: PrintStream = System.out

  override val isTty: Boolean
    get() = Platform.isTerminal

  override val width: Int
    get() = jline().size.columns.takeIf { it > 0 } ?: DEFAULT_WIDTH

  private val jlineLock = Any()
  private var jlineInstance: JlineTerminal? = null

  private fun jline(): JlineTerminal =
      synchronized(jlineLock) {
        jlineInstance
            ?: TerminalBuilder.builder()
                .system(true)
                .dumb(true)
                // Where everything is drawn. JLine closes it in a shutdown hook of its own, so
                // whoever has something to say at the end says it before the program exits.
                .systemOutput(TerminalBuilder.SystemOutput.SysErrOrSysOut)
                // Or JLine takes the JVM's own handler away, and Ctrl-C ends it without its hooks.
                .nativeSignals(false)
                .build()
                .also { jlineInstance = it }
      }

  override fun write(text: String) {
    screen.print(text)
  }

  override fun writeLine(text: String) {
    screen.println(text)
  }

  override fun writeData(text: String) {
    out.println(text)
    out.flush()
  }

  override val isDataRead: Boolean
    get() = !out.checkError()

  override fun flush() {
    screen.flush()
  }

  override fun enterRawMode(): AutoCloseable {
    val t = jline()
    val saved = t.enterRawMode()
    // JLine leaves ISIG enabled by default; clear it so Ctrl+C arrives as byte 3 in the reader
    // instead of terminating the JVM before PromptCancelledException can propagate.
    val attrs = Attributes(t.attributes)
    attrs.setLocalFlag(Attributes.LocalFlag.ISIG, false)
    t.attributes = attrs
    return restoring(t, saved)
  }

  override fun disableEcho(): AutoCloseable {
    val t = jline()
    val saved = Attributes(t.attributes)
    t.attributes = Attributes(saved).apply { setLocalFlag(Attributes.LocalFlag.ECHO, false) }
    return restoring(t, saved)
  }

  private fun restoring(t: JlineTerminal, saved: Attributes) = AutoCloseable {
    try {
      t.attributes = saved
    } catch (_: Exception) {
      // best-effort — terminal may already be torn down during shutdown
    } catch (_: IOError) {
      // which JLine makes of an IOException
    }
  }

  override fun reader(): NonBlockingReader = jline().reader()
}
