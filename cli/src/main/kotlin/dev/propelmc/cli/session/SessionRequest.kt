package dev.propelmc.cli.session

import dev.propelmc.cli.commands.CleanCommand
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE
import java.util.UUID

/**
 * What another program can have a session do. It leaves a file of its own in the project's
 * `.propel/` and has the session look ([LookRequests]), which takes the file away again. So only
 * those can ask who may write to the project, and with that have their code run on its server
 * anyway. The port alone is open to every user of the machine and to any page in a browser.
 *
 * **A request counts for as long as somebody waits for it**, as `--fresh-world` deletes a world. So
 * the program holds a lock on its file meanwhile, which the system lets go of however it ends. A
 * session that was suspended has nothing to do for those who have given up, and neither has the
 * next one for what a killed one has left.
 */
internal enum class SessionRequest(
    private val word: String,
    /** What does the same in the session's own terminal, but for Ctrl-C. */
    val key: Key?,
) {
  RELOAD("reload", Key.SWAP),
  FRESH_DATA("fresh-data", Key.RESET_DEPENDENCIES),
  FRESH_WORLD("fresh-world", Key.RESET_WORLD),
  STOP("stop", null);

  /** Leaves it for the session, until it is closed. */
  fun leave(projectDir: File): Left {
    val directory = File(projectDir, CleanCommand.STATE_DIR).toPath()
    while (true) {
      val file = directory.resolve("$PREFIX$word.${UUID.randomUUID()}")
      val channel = FileChannel.open(file, CREATE_NEW, WRITE)
      // A session that has looked before there was a lock has taken it for nobody's.
      if (lock(channel, shared = false) != null && Files.exists(file)) return Left(file, channel)
      channel.close()
      Files.deleteIfExists(file)
    }
  }

  /** One as the program has it that has made it, and waits for as long as this is open. */
  class Left(private val file: Path, private val channel: FileChannel) : AutoCloseable {
    val isTaken: Boolean
      get() = !Files.exists(file)

    /**
     * False when a session has it already. An old Windows does not delete it once more while this
     * has it open, but fails.
     */
    fun takeBack(): Boolean = !isTaken && Files.deleteIfExists(file)

    /** Has it count from here on although nobody waits. */
    fun leaveToSession() {
      channel.write(ByteBuffer.wrap(byteArrayOf(1)))
    }

    override fun close() {
      channel.use { takeBack() }
    }
  }

  /** One as the session has it that has taken it. */
  class Taken(val request: SessionRequest, private val channel: FileChannel) : AutoCloseable {
    /** Whether somebody still waits for it, or has left it to the session. */
    val isWanted: Boolean
      get() = channel.size() > 0 || lock(channel, shared = true)?.release() == null

    override fun close() = channel.close()
  }

  companion object {
    private const val PREFIX = "session."

    /** The request that the file called [name] is, if it is one. */
    fun of(name: String): SessionRequest? = entries.firstOrNull {
      name.startsWith("$PREFIX${it.word}.")
    }

    /** Takes all that somebody waits for in [projectDir], and removes what nobody does. */
    fun takeAll(projectDir: File): List<Taken> {
      val directory = File(projectDir, CleanCommand.STATE_DIR)
      return directory.list().orEmpty().mapNotNull { name ->
        of(name)?.let { take(it, directory.toPath().resolve(name)) }
      }
    }

    private fun take(request: SessionRequest, file: Path): Taken? {
      var opened: FileChannel? = null
      var taken: Taken? = null
      try {
        val channel = FileChannel.open(file, READ).also { opened = it }
        // Held until the file is gone, or its program could think that it has left it in time.
        val ofNobody = lock(channel, shared = true)
        Files.deleteIfExists(file)
        if (ofNobody == null) taken = Taken(request, channel)
      } catch (_: IOException) {
        // Its program has just taken it back. One that cannot be read is not to keep the others.
      } finally {
        if (taken == null) opened?.close()
      }
      return taken
    }

    /** Null when somebody else has it. A file that was opened to be read only has a shared one. */
    private fun lock(channel: FileChannel, shared: Boolean): FileLock? =
        try {
          channel.tryLock(0, Long.MAX_VALUE, shared)
        } catch (_: OverlappingFileLockException) {
          null // Somebody in this program.
        }
  }
}
