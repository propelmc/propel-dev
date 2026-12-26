package dev.propelmc.cli.testing

import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import org.jline.terminal.Size
import org.jline.terminal.impl.jni.JniNativePty
import org.jline.terminal.impl.jni.JniTerminalProvider

/**
 * A terminal that programs can be on, as a window has one for its shell. There is none on Windows.
 */
internal class PseudoTerminal(private val patienceMs: Long = 30_000) : AutoCloseable {
  private val pty = JniTerminalProvider().open(null, Size(COLUMNS, ROWS)) as JniNativePty
  private val said = StringBuffer()

  /** What a stream of a program goes to that is to be on this terminal. */
  val file = File(pty.name)

  /** All that programs have written on it so far. */
  val text: String
    get() = said.toString()

  private val reader =
      thread(isDaemon = true) {
        val screen = pty.masterInput.reader()
        try {
          while (true) said.append(screen.read().takeIf { it >= 0 }?.toChar() ?: break)
        } catch (_: IOException) {
          // As Linux says that no program is on it any more.
        }
      }

  val isRead: Boolean
    get() = reader.isAlive

  fun awaiting(words: String) {
    val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(patienceMs)
    while (words !in text) {
      check(System.nanoTime() < deadline) { "no \"$words\" in:\n$text" }
      Thread.sleep(PAUSE_MS)
    }
  }

  /**
   * The programs' side first, which `pty.close()` leaves open, as [reader] only ends once nobody
   * has that. While it reads, macOS would never return from closing the other side.
   */
  override fun close() {
    pty.slaveOutput.close()
    reader.join(patienceMs)
    check(!isRead) { "a program is still on the terminal, which has:\n$text" }
    pty.masterInput.close()
  }

  private companion object {
    const val COLUMNS = 120
    const val ROWS = 40
    const val PAUSE_MS = 10L
  }
}
