package dev.propelmc.cli.session

import com.google.gson.Gson
import com.google.gson.JsonParseException
import dev.propelmc.cli.commands.CleanCommand
import dev.propelmc.cli.ui.TerminalUI
import dev.propelmc.cli.util.replaceFile
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

/**
 * What a running session tells other programs about itself, in `.propel/session.json`. `propel dev
 * exec` finds the server with it: by its name alone it could not tell the session's from one that a
 * snapshot is being made in, nor whether the plugin runs there yet. One that a killed session left
 * behind says nothing: whether there is a session is for the [SessionLock] to say.
 */
internal data class SessionRecord(
    /** Whether a round is under way, which may put another server in the place of this one. */
    val working: Boolean = false,
    /** The id of the server that the plugin runs on, or null when there is none. */
    val server: String? = null,
    /** Whether there is none because it stopped by itself. */
    val crashed: Boolean = false,
) {
  /** Keeps the record of the session in [projectDir], and removes it at the end. */
  class Keeper(projectDir: File, private val ui: TerminalUI) : AutoCloseable {
    private val file = fileIn(projectDir)
    private var hasFailed = false

    fun write(record: SessionRecord) {
      try {
        patiently { replaceFile(file) { Files.writeString(it, gson.toJson(record)) } }
      } catch (e: IOException) {
        // The session can do without. The last record must not stand for this one.
        close()
        if (!hasFailed) ui.warning("'propel dev exec' will not find this session: ${e.message}")
        hasFailed = true
      }
    }

    override fun close() {
      try {
        patiently { Files.deleteIfExists(file) }
      } catch (_: IOException) {
        // Nobody reads it once the lock is gone.
      }
    }

    /** Windows replaces and deletes no file that somebody is just reading. */
    private fun patiently(work: () -> Unit) {
      repeat(ATTEMPTS - 1) {
        try {
          return work()
        } catch (_: IOException) {
          Thread.sleep(PAUSE_MS)
        }
      }
      work()
    }
  }

  companion object {
    const val FILE = "session.json"
    private const val ATTEMPTS = 10
    private const val PAUSE_MS = 10L
    private val gson = Gson()

    private fun fileIn(projectDir: File): Path =
        File(projectDir, CleanCommand.STATE_DIR).toPath().resolve(FILE)

    /** Null when there is none, or none that can be read just now. */
    fun read(projectDir: File): SessionRecord? =
        try {
          gson.fromJson(Files.readString(fileIn(projectDir)), SessionRecord::class.java)
        } catch (_: IOException) {
          null
        } catch (_: JsonParseException) {
          null
        }
  }
}
