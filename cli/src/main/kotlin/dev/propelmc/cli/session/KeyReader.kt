package dev.propelmc.cli.session

import java.io.IOException
import org.jline.utils.NonBlockingReader

/** What a key does in a running session. */
internal enum class Key(
    val letter: Char,
    private val command: String,
    /** What the next server begins without. It is a fresh one with each of them. */
    val startsOver: StartOver = StartOver.NOTHING,
) {
  SWAP('s', "propel dev reload"),
  RESET_DEPENDENCIES('d', "propel dev reload --fresh-data", StartOver.DEPENDENCIES),
  RESET_WORLD('r', "propel dev reload --fresh-world", StartOver.EVERYTHING);

  /** What to press, for the user. */
  val howTo: String
    get() = "$letter + Enter"

  /** The same where the session may have no terminal, or somebody reads it in another one. */
  val howToAnywhere: String
    get() = "$howTo or '$command'"
}

/**
 * Reads the session's keys on a thread of its own: a letter and Enter. [read] is
 * [dev.propelmc.cli.ui.InteractivePrompts.readTyped]. Any other line means nothing, and neither
 * does the end of the input, or a terminal that is gone: the session goes on without keys.
 */
internal class KeyReader(
    private val read: (timeoutMs: Long) -> Int,
    private val onKey: (Key) -> Unit,
) : AutoCloseable {
  @Volatile private var running = true

  init {
    Thread(::readLines, "session-keys").apply {
      isDaemon = true
      start()
    }
  }

  private fun readLines() {
    val line = StringBuilder()
    while (running) {
      when (val typed = readOne()) {
        NonBlockingReader.READ_EXPIRED -> {}
        NonBlockingReader.EOF -> return
        '\r'.code,
        '\n'.code -> {
          val letter = line.trim().singleOrNull()?.lowercaseChar()
          line.clear()
          if (running) Key.entries.firstOrNull { it.letter == letter }?.let(onKey)
        }
        else -> line.appendCodePoint(typed)
      }
    }
  }

  private fun readOne(): Int =
      try {
        read(POLL_MS)
      } catch (_: IOException) {
        NonBlockingReader.EOF
      }

  /** Does not wait for the thread: as long as nobody presses Enter, nothing ends its read. */
  override fun close() {
    running = false
  }

  private companion object {
    const val POLL_MS = 200L
  }
}
