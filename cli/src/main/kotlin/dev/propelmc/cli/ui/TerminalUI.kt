package dev.propelmc.cli.ui

import dev.propelmc.cli.ui.Ansi.bold
import dev.propelmc.cli.ui.Ansi.brightWhite
import dev.propelmc.cli.ui.Ansi.cyan
import dev.propelmc.cli.ui.Ansi.dim
import dev.propelmc.cli.ui.Ansi.green
import dev.propelmc.cli.ui.Ansi.red
import dev.propelmc.cli.ui.Ansi.yellow
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Public CLI rendering facade. Owns concurrency (a [ReentrantLock]), formatting (Ansi colors), and
 * the spinner thread; delegates all state-machine and I/O work to [BlockState] + [BlockRenderer].
 *
 * One instance per CLI process. Constructed in `main` with an [AnsiTerminal] and threaded through
 * every command, and helper via constructor injection. Tests construct a
 * `TerminalUI(RecordingTerminal())` and assert on the recorded writes.
 *
 * The block/footer rules — separator handling, PERSIST vs TRANSIENT semantics, log interleaving
 * above the pinned footer, spinner frame management — all live in [BlockState] and are
 * unit-testable without a real terminal.
 *
 * [quiet] is `propel --quiet`: no [header], no [hint], and the commands leave out what only
 * decorates (the session's opening summary). What the user needs to act on, such as what `dev
 * clean` deletes or where to join the server, is never left out. [verbose] is `propel --verbose`:
 * the runtime's own words below an error.
 */
class TerminalUI(
    private val terminal: Terminal,
    var quiet: Boolean = false,
    var verbose: Boolean = false,
) {
  companion object {
    /** What [warning] begins with. What [status] adds to it has no mark of its own. */
    const val WARNING = "⚠"
    private const val SPINNER_FRAME_INTERVAL_MS = 80L
    private const val SPINNER_THREAD_JOIN_TIMEOUT_MS = 200L
  }

  /**
   * Controls what trailing footer [phase] opens after its body returns.
   * - [Watching]: "Watching for changes..." transient footer (normal success flow)
   * - [Waiting]: "Waiting for changes..." transient footer (build/server failure flow)
   * - [None]: no trailing footer (terminal states — shutdown, unrecoverable error)
   */
  enum class PhaseEnd {
    Watching,
    Waiting,
    None,
  }

  private val lock = ReentrantLock()

  /** Only once something is drawn: it takes a moment to find out about the terminal. */
  private val state by lazy { BlockState(terminal.isTty) { terminal.width } }
  private val renderer = BlockRenderer(Writer(terminal))

  private var hasDrawn = false

  /** Where a copy of all that is said goes, line by line, and what is in it by now. */
  private var copy: ((String) -> Unit)? = null
  private val copied = BlockState(isTty = false)

  /** From now on, [write] gets every line as well, as it is where there is no terminal. */
  fun copyTo(write: (String) -> Unit) = lock.withLock { copy = write }

  /** Hears of each step that takes a while, as it begins: what [spin] shows. */
  @Volatile var onStep: (String) -> Unit = {}

  /** For the copy alone, where the terminal has it in another form. */
  fun log(text: String) = lock.withLock { copy?.invoke(text) }

  /** Drives [state] under the lock and renders the resulting ops. */
  private inline fun run(block: BlockState.() -> List<RenderOp>) {
    lock.withLock {
      render(state.block())
      val write = copy ?: return
      for (op in copied.block()) if (op is RenderOp.WriteLine) write(Ansi.strip(op.text))
    }
  }

  private fun render(ops: List<RenderOp>) {
    if (ops.isEmpty()) return
    hasDrawn = true
    renderer.render(ops)
  }

  // ── Block lifecycle (internal — invoked by block { } / phase { }) ──

  @PublishedApi
  internal fun beginBlock(persist: Boolean = true) {
    val type = if (persist) BlockState.BlockType.PERSIST else BlockState.BlockType.TRANSIENT
    run { beginBlock(type) }
  }

  @PublishedApi internal fun endBlock() = run { endBlock() }

  @PublishedApi internal fun discardBlock() = run { discardBlock() }

  /**
   * Scoped PERSIST block. Use for command one-shot output:
   * ```
   * TerminalUI.block {
   *     success("Done")
   *     info("files", "12 changed")
   * }
   * ```
   *
   * The lambda receiver is `TerminalUI`, so emit calls are unqualified. The block closes on scope
   * exit even if [body] throws — "forgot to endBlock" becomes impossible.
   */
  inline fun <T> block(body: TerminalUI.() -> T): T {
    beginBlock(persist = true)
    try {
      return body()
    } finally {
      endBlock()
    }
  }

  /**
   * Scoped iteration block for dev-server loops. Discards any prior pinned footer, opens a PERSIST
   * block, runs [body], closes it, then opens a trailing TRANSIENT footer whose label is determined
   * by [body]'s return value.
   *
   * Exceptions inside [body] clear the pinned footer and rethrow — the block doesn't leak.
   */
  inline fun phase(body: TerminalUI.() -> PhaseEnd) {
    discardBlock()
    beginBlock(persist = true)
    var completed = false
    val end: PhaseEnd
    try {
      end = body()
      completed = true
    } finally {
      if (!completed) discardBlock()
    }
    endBlock()
    when (end) {
      PhaseEnd.Watching -> {
        beginBlock(persist = false)
        status("Watching for changes...")
      }
      PhaseEnd.Waiting -> {
        beginBlock(persist = false)
        status("Waiting for changes...")
      }
      PhaseEnd.None -> Unit
    }
  }

  /**
   * Clears any pinned footer. Safety net for shutdown hooks; also used between dev-server phases
   * when a health-check fails. Idempotent — no-op if nothing is pinned.
   */
  fun clearPinnedFooter() = run { discardBlock() }

  /**
   * Commits the current sub-group of lines and opens a fresh sub-block of the same type. Use inside
   * a [phase] body to insert a section boundary between two visually separate groups of output
   * without breaking out of the phase. The committed group is promoted to permanent scrollback, so
   * if the phase body later throws, only the new group is discarded.
   */
  fun nextSection() = run { nextSection() }

  // ── Output ─────────────────────────────────────────────────────────

  private fun emit(text: String) = run { emit(text) }

  /**
   * Prints [text] as it is on stdout, for a program to read: what a command was asked for, with no
   * indent and no colour, and not left out when [quiet]. All else that this prints is on stderr.
   */
  fun data(text: String) = terminal.writeData(text)

  /** Whether somebody still reads what [data] prints, as far as that shows. */
  val isDataRead: Boolean
    get() = terminal.isDataRead

  /** Prints a server log line above the pinned footer. */
  fun serverLog(line: String) = run { serverLog(line) }

  // ── Out-of-block primitives ────────────────────────────────────────

  fun cancelled() = run { cancelled("  ${yellow(WARNING)}  ${dim("Cancelled")}") }

  fun header(version: String) = run {
    // The header also begins a view, which a quiet one needs as much.
    val ops = header("  ${cyan("✈")}  ${bold(cyan("Propel Dev"))} ${dim("v$version")}")
    if (quiet) emptyList() else ops
  }

  /**
   * Bold subtitle line printed directly under [header]. Bypasses the block system since it appears
   * before any block activity.
   */
  fun subtitle(text: String) = run { subtitle("  ${bold(brightWhite(text))}") }

  /**
   * Marks the end of a "view". Emits one trailing blank line so the shell prompt has breathing
   * room, if there is any. Idempotent within a view (reset by [header]).
   */
  fun endView() = run { if (hasDrawn) endView() else emptyList() }

  // ── Typed status emitters ──────────────────────────────────────────

  fun success(message: String, duration: String? = null) {
    val text =
        if (duration != null) "  ${green("✓")}  $message ${dim(duration)}"
        else "  ${green("✓")}  $message"
    emit(text)
  }

  fun error(message: String, duration: String? = null) {
    val text =
        if (duration != null) "  ${red("✗")}  $message ${dim(duration)}"
        else "  ${red("✗")}  $message"
    emit(text)
  }

  fun info(label: String, value: String) {
    emit("  ${dim("➜")}  ${bold(brightWhite(label))}  $value")
  }

  /**
   * Something the session can continue without, but the user would be wrong to assume is fine —
   * louder than [info], quieter than [error], which is reserved for a step that actually failed.
   */
  fun warning(message: String) {
    emit("  ${yellow(WARNING)}  $message")
  }

  /** About a snapshot that no test player was in: [message], and what can be done. */
  fun joinWarning(message: String) {
    warning(message)
    status("'propel dev --refresh' tries it again")
    status("If nobody is to get in, set 'warmup_join = false' under [snapshot] in propel.toml")
  }

  fun status(message: String) {
    emit("  ${dim(message)}")
  }

  /** What can be done next, where nothing is wrong. Left out when [quiet]. */
  fun hint(message: String) {
    if (!quiet) status(message)
  }

  fun change(message: String) {
    emit("  ${yellow("⟳")}  $message")
  }

  fun totalTime(duration: String) {
    emit("  ${dim("total $duration")}")
  }

  fun buildError(filePath: String, line: Int?, errorText: String) {
    val location = if (line != null) "$filePath:$line" else filePath
    emit("  ${brightWhite(location)}")
    for (errLine in errorText.lines()) {
      emit("  ${red(errLine)}")
    }
  }

  fun blank() {
    emit("")
  }

  fun fileCreated(path: String) {
    emit("  ${green("✓")} $path")
  }

  // ── Spinner ────────────────────────────────────────────────────────

  /**
   * Updates the detail text shown after the spinner message on the same line. Only meaningful while
   * a [spin] block is executing; otherwise falls back to a normal status emit.
   */
  fun spinSubstatus(text: String) = run { setSpinnerSubstatus(text) }

  /**
   * Runs [block] while showing a spinner with [message] pinned in the footer. Server logs scroll
   * above; the spinner stays at the bottom. Code inside [block] can call [spinSubstatus] to update
   * detail text.
   */
  fun <T> spin(message: String, block: () -> T): T {
    onStep(message.removeSuffix("..."))
    val autoBlock = lock.withLock {
      val auto = !state.isBlockActive
      if (auto) beginBlock()
      run { setSpinner(message, null) }
      auto
    }

    val done = CountDownLatch(1)
    val thread =
        Thread(
            {
              // A sleep would hold up whatever follows a step until the end of the frame.
              while (!done.await(SPINNER_FRAME_INTERVAL_MS, TimeUnit.MILLISECONDS)) {
                lock.withLock { if (done.count > 0) run { tickSpinner() } }
              }
            },
            "spinner",
        )
    thread.isDaemon = true
    thread.start()

    return try {
      block()
    } finally {
      done.countDown()
      thread.join(SPINNER_THREAD_JOIN_TIMEOUT_MS)
      lock.withLock {
        run { clearSpinner() }
        if (autoBlock) endBlock()
      }
    }
  }
}
