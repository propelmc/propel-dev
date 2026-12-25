package dev.propelmc.cli.ui

import java.util.concurrent.CopyOnWriteArrayList
import org.jline.utils.NonBlockingReader

/**
 * Test fake [Terminal] that captures every write into a buffer instead of touching `System.out`.
 *
 * Tests construct a `RecordingTerminal()`, hand it to [TerminalUI] / [InteractivePrompts], drive
 * the code under test, and assert on [writes] (whole-line writes) or [raw] (the full unbuffered
 * stream including partial-line ANSI sequences).
 *
 * `isTty` defaults to true so the block-pinning code paths exercise — set [isTty] = false to test
 * the non-TTY scroll-commit path.
 *
 * Pass a [scriptedReader] to drive `InteractivePrompts` keystroke input. Defaults to an empty
 * reader that always returns EOF, which is fine for `TerminalUI` tests. Tests that care about
 * raw-mode lifecycle can read [rawModeEntries] and [isRaw].
 */
class RecordingTerminal(
    override val isTty: Boolean = true,
    override val width: Int = 80,
    private val scriptedReader: NonBlockingReader = EmptyReader,
) : Terminal {
  // A session writes from several threads while the test reads.
  private val buffer = StringBuffer()
  private val lineWrites = CopyOnWriteArrayList<String>()
  private val dataWrites = CopyOnWriteArrayList<String>()
  private var rawModeEntryCount = 0

  /** Every line emitted via [writeLine], in order. */
  val writes: List<String>
    get() = lineWrites.toList()

  /** What a program would read, in order. */
  val data: List<String>
    get() = dataWrites.toList()

  /** Full unbuffered output including partial-line writes (ANSI sequences, prompts). */
  val raw: String
    get() = buffer.toString()

  /** How many times [enterRawMode] has been invoked. Useful for asserting nested-view reuse. */
  val rawModeEntries: Int
    get() = rawModeEntryCount

  /** Whether keys go to whoever reads them, so that Ctrl-C ends nothing. */
  @Volatile
  var isRaw = false
    private set

  override fun write(text: String) {
    buffer.append(text)
  }

  override fun writeLine(text: String) {
    buffer.append(text).append('\n')
    lineWrites += text
  }

  override fun writeData(text: String) {
    dataWrites += text
  }

  override var isDataRead = true

  override fun flush() {
    // no-op — buffer is in-memory, nothing to flush
  }

  override fun enterRawMode(): AutoCloseable {
    rawModeEntryCount++
    isRaw = true
    return AutoCloseable { isRaw = false }
  }

  /** Whether typing shows right now. */
  var echoes = true
    private set

  override fun disableEcho(): AutoCloseable {
    echoes = false
    return AutoCloseable { echoes = true }
  }

  override fun reader(): NonBlockingReader = scriptedReader

  /** Erases the recorded buffer and line list. Call between phases of a multi-step test. */
  fun clear() {
    buffer.setLength(0)
    lineWrites.clear()
  }

  private object EmptyReader : NonBlockingReader() {
    override fun read(timeout: Long, isPeek: Boolean): Int = -1

    override fun close() {
      // no-op — empty reader holds no resources
    }

    override fun readBuffered(buf: CharArray): Int = -1

    override fun readBuffered(buf: CharArray, offset: Int, length: Int, timeout: Long): Int = -1
  }
}
