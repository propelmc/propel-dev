package dev.propelmc.cli.session

import dev.propelmc.cli.commands.CleanCommand
import dev.propelmc.cli.commands.CommandFailed
import dev.propelmc.cli.propel.PropelApiException
import java.io.File
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.WRITE

/** What a second session in [projectDir] ends with. */
internal class AlreadyRuns(projectDir: File) :
    CommandFailed(
        PropelApiException.IN_USE,
        "Another 'propel dev' is running in this project" +
            SessionRecord.read(projectDir)?.address?.let { ", at $it" }.orEmpty(),
        listOf(
            "'propel dev logs -f' shows what it says. If it is yours, 'propel dev stop' ends it"
        ),
    )

/** Keeps a project to one session at a time. The system lets go of it however the session ends. */
internal class SessionLock private constructor(private val channel: FileChannel) : AutoCloseable {
  override fun close() = channel.close()

  companion object {
    const val FILE = "session.lock"
    private const val ATTEMPTS = 5
    private const val PAUSE_MS = 20L

    /** Null when another session has it. One that only looks ([isHeld]) has it for a moment. */
    fun take(projectDir: File): SessionLock? {
      val file = fileIn(projectDir)
      Files.createDirectories(file.parent)
      repeat(ATTEMPTS - 1) {
        tryTake(file)?.let {
          return it
        }
        Thread.sleep(PAUSE_MS)
      }
      return tryTake(file)
    }

    /** Whether a session runs in [projectDir], or a `propel dev clean`. */
    fun isHeld(projectDir: File): Boolean {
      val file = fileIn(projectDir)
      if (!Files.exists(file)) return false
      val lock = tryTake(file) ?: return true
      lock.close()
      return false
    }

    /**
     * Has [work] done while no session can begin in [projectDir]. Not where one runs, nor where
     * none ever has or the folder is away: nothing is made there.
     */
    fun whileFree(projectDir: File, work: () -> Unit) {
      val file = fileIn(projectDir)
      if (Files.exists(file)) tryTake(file)?.use { work() }
    }

    private fun fileIn(projectDir: File): Path =
        File(projectDir, CleanCommand.STATE_DIR).toPath().resolve(FILE)

    private fun tryTake(file: Path): SessionLock? {
      val channel = FileChannel.open(file, CREATE, WRITE)
      val held =
          try {
            channel.tryLock()
          } catch (_: OverlappingFileLockException) {
            null // Held within this process.
          } catch (e: IOException) {
            channel.close()
            throw e
          }
      if (held != null) return SessionLock(channel)
      channel.close()
      return null
    }
  }
}
