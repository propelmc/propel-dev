package dev.propelmc.cli.session

import org.jline.utils.NonBlockingReader

/** What a key does in a running session. */
internal enum class Key(val letter: Char) {
  SWAP('s'),
  RESET_WORLD('r'),
}

/**
 * Reads the session's keys on a thread of its own: a letter and Enter. [read] is
 * [dev.propelmc.cli.ui.InteractivePrompts.readTyped]. Any other line means nothing, and neither
 * does the end of the input: the session goes on without keys.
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
      when (val typed = read(POLL_MS)) {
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

  /** Does not wait for the thread: as long as nobody presses Enter, nothing ends its read. */
  override fun close() {
    running = false
  }

  private companion object {
    const val POLL_MS = 200L
  }
}
