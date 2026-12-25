package dev.propelmc.cli.session

import dev.propelmc.cli.commands.CleanCommand
import java.io.File
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.Path

/**
 * What another program can have a session do. It leaves an empty file in the project's `.propel/`
 * and has the session look ([LookRequests]), which takes the file away again. So only those can ask
 * who may write to the project, and with that have their code run on its server anyway. The port
 * alone is open to every user of the machine and to any page in a browser.
 */
internal enum class SessionRequest(
    private val file: String,
    /** What does the same in the session's own terminal, but for Ctrl-C. */
    val key: Key?,
) {
  RELOAD("session.reload", Key.SWAP),
  FRESH_DATA("session.fresh-data", Key.RESET_DEPENDENCIES),
  FRESH_WORLD("session.fresh-world", Key.RESET_WORLD),
  STOP("session.stop", null);

  fun leave(projectDir: File) {
    try {
      Files.createFile(fileIn(projectDir))
    } catch (_: FileAlreadyExistsException) {
      // Somebody else asks for the same.
    }
  }

  fun isLeft(projectDir: File): Boolean = Files.exists(fileIn(projectDir))

  /** Whether somebody has left it. From here on, nobody has. */
  fun take(projectDir: File): Boolean = Files.deleteIfExists(fileIn(projectDir))

  private fun fileIn(projectDir: File): Path =
      File(projectDir, CleanCommand.STATE_DIR).toPath().resolve(file)

  companion object {
    val FILES = entries.map { it.file }
  }
}
