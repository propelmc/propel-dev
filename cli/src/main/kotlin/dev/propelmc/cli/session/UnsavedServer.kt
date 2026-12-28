package dev.propelmc.cli.session

import com.google.gson.JsonParseException
import dev.propelmc.cli.config.DevWorld
import dev.propelmc.cli.config.ReloadMode
import dev.propelmc.cli.util.patiently
import dev.propelmc.cli.util.replaceFile
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

/**
 * The server that has more of the project's world than there is here. A session that was killed
 * leaves the server and this, and the next one goes on with both, as if it had started that server
 * itself.
 *
 * **It must never name a server that does not have the whole state**, as what that one holds takes
 * the place of what is here. So it is written once the plugin runs, and is gone before the server
 * is.
 */
internal data class UnsavedServer(
    val server: String,
    val mode: ReloadMode,
    val world: String,
    val plugin: String,
    /** What the companion was told of the [world], which is null where it is the server's own. */
    val devWorld: String?,
    /** When the build began that runs there, in milliseconds since 1970. */
    val codeFrom: Long,
    /** Whether the plugin was stopped since, to save its state. */
    val pluginStopped: Boolean = false,
) {
  /** Only to save it: this knows nothing of how the world began. */
  fun stateIn(projectDir: File) =
      DevState(projectDir.toPath(), mode, DevWorld(world, null, emptyMap()), plugin)

  /** Where the session in [projectDir] keeps it. */
  class Keeper(projectDir: File) {
    private val file = fileIn(projectDir)

    /** Whether there is one, also if [read] can make nothing of it. */
    val isThere: Boolean
      get() = Files.exists(file)

    /** Null when there is none, or none that says all of it. */
    fun read(): UnsavedServer? =
        try {
          gson.fromJson(Files.readString(file), Content::class.java)?.complete()
        } catch (_: IOException) {
          null
        } catch (_: JsonParseException) {
          null
        } catch (_: IllegalArgumentException) {
          null
        }

    /** The session can do without. That `.propel` cannot be written to, it says elsewhere. */
    fun write(unsaved: UnsavedServer) {
      try {
        patiently { replaceFile(file) { Files.writeString(it, gson.toJson(unsaved)) } }
      } catch (_: IOException) {
        // What was there names a server that runs the plugin as well, or none.
      }
    }

    /** Throws when it stays, as then nothing may take the place of the server. */
    fun clear() = patiently { Files.deleteIfExists(file) }
  }

  /** As Gson reads it, which leaves out what it does not find. */
  private class Content(
      val server: String? = null,
      val mode: ReloadMode? = null,
      val world: String? = null,
      val plugin: String? = null,
      val devWorld: String? = null,
      val codeFrom: Long? = null,
      val pluginStopped: Boolean = false,
  ) {
    fun complete() =
        UnsavedServer(
            requireNotNull(server),
            requireNotNull(mode),
            requireNotNull(world),
            requireNotNull(plugin),
            devWorld,
            requireNotNull(codeFrom),
            pluginStopped,
        )
  }

  companion object {
    const val FILE = "unsaved.json"

    /** What the next session does, for the user. */
    const val GOES_ON = "goes on with its server, as long as that runs"
    private val gson = StateFiles.gson

    /** Whether a session was cut off in [projectDir], if none runs there. */
    fun isThere(projectDir: File): Boolean = Keeper(projectDir).isThere

    private fun fileIn(projectDir: File): Path = StateFiles.pathIn(projectDir, FILE)
  }
}
