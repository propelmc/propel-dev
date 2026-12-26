package dev.propelmc.cli.session

import com.google.gson.FieldNamingPolicy
import com.google.gson.GsonBuilder
import com.google.gson.JsonParseException
import dev.propelmc.cli.commands.CleanCommand
import dev.propelmc.cli.propel.PropelApiException
import dev.propelmc.cli.ui.TerminalUI
import dev.propelmc.cli.util.ProcessIds
import dev.propelmc.cli.util.formatAge
import dev.propelmc.cli.util.replaceFile
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

/**
 * What a running session tells other programs about itself, in `.propel/session.json`. `propel dev
 * exec` finds the server with it: by its name alone it could not tell the session's from one that a
 * snapshot is being made in, nor what runs there. Whether there is a session is for the
 * [SessionLock] to say: one that could not save its world leaves its record behind, with the
 * [problem], one in the background that never was ready does with the [startProblem], or with both,
 * and so does one that was killed. **Its keys are in Propel's module contract.**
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
    /** Where players join the [server]. */
    val address: String? = null,
    /** Where the others of its ports are that the project names, or null without any. */
    val ports: List<Port>? = null,
    /** Where the session takes [LookRequests]. */
    val port: Int? = null,
    /** The session's own process. */
    val pid: Long? = null,
    /**
     * When that began, in milliseconds since 1970. It tells the process from another one with the
     * same [pid], as in a container, or later.
     */
    val pidSince: Long? = null,
    /** What it is at while it is [working], once there is something to say of that. */
    val doing: String? = null,
    /** What it was started with ([SessionOptions]). */
    val options: Map<String, String>? = null,
    /**
     * Why the session has ended before it was ready. Whoever has started it may not have waited.
     */
    val startProblem: RoundProblem? = null,
    /**
     * What was to start over with the last round and was [kept][StartOver.called]: no other server
     * came, or nobody waited for that any more.
     */
    val kept: String? = null,
) {
  /** One of the server's ports by its [number] there, and its [address] on this machine. */
  data class Port(val number: Int, val address: String)

  /** Why a session at rest does not have what was last saved on a server. Null when it has. */
  val trouble: RoundProblem?
    get() = problem ?: NOTHING_RUNS.takeIf { server == null }

  /** What there still is with a [problem], for the user. */
  fun whatIsLeft(): String {
    val left =
        if (server == null) "The next save starts another server"
        else "The server still runs the code from ${ageOfCode()}"
    return if (kept == null) left else "$left. The $kept was kept: ask again once that is put right"
  }

  /** How long ago the build began that runs. */
  fun ageOfCode(): String = "${formatAge(System.currentTimeMillis() - (codeFrom ?: 0))} ago"

  /** Keeps the record of the session in [projectDir], and removes it at the end. */
  class Keeper(
      projectDir: File,
      private val ui: TerminalUI,
      port: Int,
      private var options: Map<String, String>? = null,
      private val replace: (target: Path, write: (Path) -> Unit) -> Unit = ::replaceFile,
  ) : AutoCloseable {
    private val file = fileIn(projectDir)
    private val own = ProcessHandle.current()
    private val always =
        SessionRecord(port = port, pid = own.pid(), pidSince = ProcessIds.beganAt(own))
    private var hasWarned = false

    /** Why the file does not have what was last [write]n, or null when it does. */
    @Volatile
    var failure: IOException? = null
      private set

    /** If not, nobody is to be sent to read it. */
    val isTrue: Boolean
      get() = failure == null

    fun write(record: SessionRecord) {
      if (!record.working) options = options?.let(SessionOptions::afterTheStart)
      try {
        val text =
            gson.toJson(
                record.copy(
                    port = always.port,
                    pid = always.pid,
                    pidSince = always.pidSince,
                    options = options,
                )
            )
        patiently { replace(file) { Files.writeString(it, text) } }
        failure = null
      } catch (e: IOException) {
        failure = e
        // The session can do without. The last record must not stand for this one.
        close()
        if (!hasWarned) {
          ui.warning(
              "Other commands get no answer from this session, " +
                  "as .propel cannot be written to: ${e.message}"
          )
        }
        hasWarned = true
      }
    }

    override fun close() {
      try {
        patiently { Files.deleteIfExists(file) }
      } catch (_: IOException) {
        // Nobody reads it once the lock is gone.
      }
    }
  }

  companion object {
    const val FILE = "session.json"
    val NOTHING_RUNS =
        RoundProblem(RoundProblem.PLUGIN_FAILED, "The plugin is not running on any server")
    private const val ATTEMPTS = 10
    private const val PAUSE_MS = 10L
    private val gson =
        GsonBuilder().setFieldNamingPolicy(FieldNamingPolicy.LOWER_CASE_WITH_UNDERSCORES).create()

    private fun fileIn(projectDir: File): Path =
        File(projectDir, CleanCommand.STATE_DIR).toPath().resolve(FILE)

    /** Removes what the last session has left, for whoever holds the [SessionLock]. */
    fun delete(projectDir: File) = patiently { Files.deleteIfExists(fileIn(projectDir)) }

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
  val isAboutTheWorld: Boolean
    get() = code == FLUSH_FAILED

  companion object {
    /** The build itself, before anything reached a server. */
    const val BUILD_FAILED = "build_failed"
    const val PLUGIN_FAILED = "plugin_failed"
    const val FLUSH_FAILED = "flush_failed"

    /** For a session that has ended and has no more to say of its world. */
    val WORLD_LOST =
        RoundProblem(
            FLUSH_FAILED,
            "The session has ended, but what changed in its world since the last reload is lost",
        )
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
