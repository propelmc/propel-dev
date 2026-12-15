package dev.propelmc.cli.session

import dev.propelmc.cli.commands.CleanCommand
import java.io.File
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.WRITE

/** Keeps a project to one session at a time. The system lets go of it however the session ends. */
internal class SessionLock private constructor(private val channel: FileChannel) : AutoCloseable {
  override fun close() = channel.close()

  companion object {
    const val FILE = "session.lock"

    /** Null when another session has it. */
    fun take(projectDir: File): SessionLock? {
      val state = File(projectDir, CleanCommand.STATE_DIR).toPath()
      Files.createDirectories(state)
      val channel = FileChannel.open(state.resolve(FILE), CREATE, WRITE)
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
