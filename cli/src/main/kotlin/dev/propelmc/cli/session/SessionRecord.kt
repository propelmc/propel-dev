package dev.propelmc.cli.session

import com.google.gson.FieldNamingPolicy
import com.google.gson.GsonBuilder
import com.google.gson.JsonParseException
import dev.propelmc.cli.commands.CleanCommand
import dev.propelmc.cli.propel.PropelApiException
import dev.propelmc.cli.ui.TerminalUI
import dev.propelmc.cli.util.replaceFile
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

/**
 * What a running session tells other programs about itself, in `.propel/session.json`. `propel dev
 * exec` finds the server with it: by its name alone it could not tell the session's from one that a
 * snapshot is being made in, nor what runs there. One that a killed session left behind says
 * nothing: whether there is a session is for the [SessionLock] to say.
 */
internal data class SessionRecord(
    /** Whether there is something to do or being done that may change all that follows. */
    val working: Boolean = false,
    /** The id of the server that the plugin runs on, or null when there is none. */
    val server: String? = null,
    /** When the build began that runs there, in milliseconds since 1970. */
    val codeFrom: Long? = null,
    /** Why the server, if there is one, may not have what was last saved. Null when it has. */
    val problem: RoundProblem? = null,
    /** Where the session takes [LookRequests]. */
    val port: Int? = null,
) {
  /** Keeps the record of the session in [projectDir], and removes it at the end. */
  class Keeper(
      projectDir: File,
      private val ui: TerminalUI,
      private val port: Int,
      private val replace: (target: Path, write: (Path) -> Unit) -> Unit = ::replaceFile,
  ) : AutoCloseable {
    private val file = fileIn(projectDir)
    private var hasFailed = false

    /** Whether the file has what was last [write]n. If not, nobody is to be sent to read it. */
    @Volatile
    var isTrue = false
      private set

    fun write(record: SessionRecord) {
      try {
        patiently { replace(file) { Files.writeString(it, gson.toJson(record.copy(port = port))) } }
        isTrue = true
      } catch (e: IOException) {
        isTrue = false
        // The session can do without. The last record must not stand for this one.
        close()
        if (!hasFailed) {
          ui.warning(
              "'propel dev exec' gets no answer from this session, " +
                  "as .propel cannot be written to: ${e.message}"
          )
        }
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
    private val gson =
        GsonBuilder().setFieldNamingPolicy(FieldNamingPolicy.LOWER_CASE_WITH_UNDERSCORES).create()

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

/**
 * What kept the last round from bringing the project to a server, as the terminal has it. [code] is
 * one of Propel's error codes or of Propel Box's, and [lines] are the details.
 */
internal data class RoundProblem(
    val code: String = PropelApiException.UNKNOWN,
    val message: String = "",
    val lines: List<String> = emptyList(),
) {
  companion object {
    /** The build itself, before anything reached a server. */
    const val BUILD_FAILED = "build_failed"
    const val PLUGIN_FAILED = "plugin_failed"
    const val FLUSH_FAILED = "flush_failed"
  }
}

/** What goes wrong in a round: said in the terminal, and kept for those who ask from elsewhere. */
internal class Problems(private val ui: TerminalUI) {
  /** The last one of this round, or null when all has gone well so far. */
  var last: RoundProblem? = null
    private set

  fun clear() {
    last = null
  }

  /** For one that the terminal has in other words. */
  fun keep(problem: RoundProblem) {
    last = problem
  }

  fun say(
      code: String,
      message: String,
      duration: String? = null,
      lines: List<String> = emptyList(),
  ) {
    ui.error(message, duration)
    lines.forEach(ui::status)
    keep(RoundProblem(code, message, lines))
  }
}
