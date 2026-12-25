package dev.propelmc.cli.ui

import org.jline.utils.NonBlockingReader

/**
 * The single injection seam for all terminal I/O in the CLI.
 *
 * Owns raw `System.err` and `System.out` writes, JLine raw-mode lifecycle, and the
 * [NonBlockingReader] used by [InteractivePrompts]. Every component that used to call
 * `TerminalUI.*` / `InteractivePrompts.*` now takes a [TerminalUI] or [InteractivePrompts]
 * constructed from one of these — production code uses [AnsiTerminal] (wraps the standard streams +
 * JLine), tests use a fake.
 *
 * The separation exists so that:
 * - CLI output can be captured and asserted on in unit tests (no stdout capture, no ANSI regex)
 * - interactive prompt input can be scripted from a test reader queue
 * - dev-server phase transitions, cancellation-rollback paths, and block composition become
 *   directly testable without a real terminal
 *
 * Concurrency: implementations are single-writer by convention. [TerminalUI] holds a lock around
 * its own transitions before calling into the terminal; [InteractivePrompts] holds a
 * terminal-scoped lock around raw-mode entry/exit.
 */
interface Terminal {
  /**
   * Whether somebody sits at it, who sees what is drawn and can answer (controls footer-pinning and
   * raw-mode paths).
   */
  val isTty: Boolean

  /**
   * Visible column count of the terminal. Used by [BlockState] to compute how many physical rows a
   * buffered line will occupy when wrapped, so the pinned-footer `ClearFooter` math stays correct
   * for long lines like Gradle exception messages. Read on every redraw so that a mid-session
   * window resize is picked up.
   */
  val width: Int

  /** Prints [text] without a trailing newline. Used for raw ANSI sequences and partial lines. */
  fun write(text: String)

  /** Prints [text] followed by a newline. With the default empty string, emits a blank line. */
  fun writeLine(text: String = "")

  /**
   * Prints [text] and a newline where programs read, which is stdout. Everything else is drawn on
   * stderr, as in all of Propel's modules.
   */
  fun writeData(text: String)

  /** False once what [writeData] prints goes nowhere, as in `propel dev logs -f | head`. */
  val isDataRead: Boolean

  /** Flushes the output buffer. Required after raw cursor/clear sequences before the next read. */
  fun flush()

  /**
   * Enters raw mode (line-buffering off, ISIG cleared so Ctrl+C arrives as a byte rather than
   * SIGINT). Close the returned handle to restore the previous terminal state. No-op on non-TTY
   * implementations.
   */
  fun enterRawMode(): AutoCloseable

  /**
   * Stops showing what is typed, so that it does not move the cursor below a pinned footer. Unlike
   * in raw mode, input still comes line by line and Ctrl-C is still a signal. Close the handle to
   * restore the terminal. No-op on non-TTY implementations.
   */
  fun disableEcho(): AutoCloseable

  /** The input, for keystrokes in raw mode and for lines otherwise. */
  fun reader(): NonBlockingReader
}
