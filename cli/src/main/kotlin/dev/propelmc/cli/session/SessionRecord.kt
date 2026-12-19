package dev.propelmc.cli.session

import com.google.gson.Gson
import com.google.gson.JsonParseException
import dev.propelmc.cli.commands.CleanCommand
import dev.propelmc.cli.ui.TerminalUI
import dev.propelmc.cli.util.replaceFile
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path

/**
 * What a running session tells other programs about itself, in `.propel/session.json`. `propel dev
 * exec` finds the server with it: by its name alone it could not tell the session's from one that a
 * snapshot is being made in, nor whether the plugin runs there yet.
 */
internal data class SessionRecord(
    /** The session's process. When it started tells it from a later one with the same number. */
    val pid: Long = 0,
    val startedAt: Long? = null,
    /** Whether a round is under way, which may put another server in the place of this one. */
    val working: Boolean = false,
    /** The id of the server that the plugin runs on, or null when there is none. */
    val server: String? = null,
) {
  /** A session that was killed leaves its record behind. */
  private val isAlive: Boolean
    get() =
        ProcessHandle.of(pid)
            .filter { it.isAlive && (startedAt == null || startOf(it) == startedAt) }
            .isPresent

  /** Keeps the record of this process's session in [projectDir], and removes it at the end. */
  class Keeper(projectDir: File, private val ui: TerminalUI) : AutoCloseable {
    private val file = fileIn(projectDir)
    private val process = ProcessHandle.current()
    private var hasFailed = false
    private var isClosed = false

    fun working() = write(working = true, server = null)

    /** [server]: the id of the one that commands can go to, if there is one. */
    fun waiting(server: String?) = write(working = false, server)

    @Synchronized
    private fun write(working: Boolean, server: String?) {
      if (isClosed) return
      val record = SessionRecord(process.pid(), startOf(process), working, server)
      attempt { replaceFile(file) { Files.writeString(it, gson.toJson(record)) } }
    }

    @Synchronized
    override fun close() {
      isClosed = true
      attempt { Files.deleteIfExists(file) }
    }

    /** The session can do without: only `propel dev exec` cannot. */
    private fun attempt(work: () -> Unit) {
      try {
        work()
      } catch (e: IOException) {
        if (!hasFailed) ui.warning("'propel dev exec' will not find this session: ${e.message}")
        hasFailed = true
      }
    }
  }

  companion object {
    const val FILE = "session.json"
    private val gson = Gson()

    private fun fileIn(projectDir: File): Path =
        File(projectDir, CleanCommand.STATE_DIR).toPath().resolve(FILE)

    private fun startOf(process: ProcessHandle): Long? =
        process.info().startInstant().map { it.toEpochMilli() }.orElse(null)

    /** The session that runs in [projectDir], or null when none does. */
    fun read(projectDir: File): SessionRecord? =
        try {
              gson.fromJson(Files.readString(fileIn(projectDir)), SessionRecord::class.java)
            } catch (_: NoSuchFileException) {
              null
            } catch (_: JsonParseException) {
              null // Not from a session: one puts it there as a whole.
            }
            ?.takeIf { it.isAlive }
  }
}
