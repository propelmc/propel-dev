package dev.propelmc.cli.testing

import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import org.jline.terminal.Size
import org.jline.terminal.impl.jni.JniNativePty
import org.jline.terminal.impl.jni.JniTerminalProvider

/**
 * A terminal that programs can be on, as a window has one for its shell. There is none on Windows.
 */
internal class PseudoTerminal : AutoCloseable {
  private val pty = JniTerminalProvider().open(null, Size(COLUMNS, ROWS)) as JniNativePty
  private val said = StringBuffer()

  /** What a stream of a program goes to that is to be on this terminal. */
  val file = File(pty.name)

  /** All that programs have written on it so far. */
  val text: String
    get() = said.toString()

  init {
    thread(isDaemon = true) {
      val screen = pty.masterInput.reader()
      while (true) said.append(screen.read().takeIf { it >= 0 }?.toChar() ?: break)
    }
  }

  fun awaiting(words: String) {
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(PATIENCE_S)
    while (words !in text) {
      check(System.nanoTime() < deadline) { "no \"$words\" in:\n$text" }
      Thread.sleep(PAUSE_MS)
    }
  }

  override fun close() = pty.close()

  private companion object {
    const val COLUMNS = 120
    const val ROWS = 40
    const val PATIENCE_S = 30L
    const val PAUSE_MS = 10L
  }
}
