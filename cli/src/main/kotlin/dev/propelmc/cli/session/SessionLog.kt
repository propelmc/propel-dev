package dev.propelmc.cli.session

import dev.propelmc.cli.commands.CleanCommand
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.channels.Channels
import java.nio.channels.SeekableByteChannel
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.APPEND
import java.nio.file.StandardOpenOption.CREATE

/**
 * What the session in [projectDir] has said, line by line: for `propel dev logs`, wherever its
 * terminal is, if it has one. Each session begins it anew, and it is still there afterwards. It
 * takes no more than twice [limitBytes]: a full one becomes the older one, in the place of the
 * last.
 */
internal class SessionLog(projectDir: File, private val limitBytes: Long = LIMIT_BYTES) {
  private val place = Place.free(File(projectDir, CleanCommand.STATE_DIR))
  private val file = place.file
  private val older = place.older
  private var size = 0L

  init {
    Files.write(file, ByteArray(0))
  }

  /**
   * Where a log is. That is always `session.log`, unless another program has the last one open and
   * Windows leaves it alone for that: then the new one has a number, as in `session.1.log`. The
   * highest one is the last session's.
   */
  private class Place(directory: File, private val number: Int) {
    val file: Path = directory.toPath().resolve(if (number == 0) FILE else "session.$number.log")
    val older: Path = file.resolveSibling("${file.fileName}$OLDER")

    /** False when somebody has it. The first one stays, for whoever reads along ([Reader]). */
    private fun clear(): Boolean =
        try {
          Files.deleteIfExists(older)
          if (number == 0) Files.write(file, ByteArray(0)) else Files.deleteIfExists(file)
          true
        } catch (_: IOException) {
          false
        }

    companion object {
      /** The last session's, or null when there was none. */
      fun last(directory: File): Place? =
          directory.list().orEmpty().mapNotNull(::numberOf).maxOrNull()?.let {
            Place(directory, it)
          }

      /** One that nobody has. What is left of the others goes. */
      fun free(directory: File): Place {
        val last = last(directory)?.number ?: 0
        val taken = (last downTo 0).firstOrNull { !Place(directory, it).clear() }
        return Place(directory, if (taken == null) 0 else taken + 1)
      }
    }
  }

  fun add(line: String) {
    val bytes = "$line\n".toByteArray()
    try {
      if (size + bytes.size > limitBytes) {
        Files.move(file, older, REPLACE_EXISTING)
        size = 0
      }
      Files.write(file, bytes, CREATE, APPEND)
      size += bytes.size
    } catch (_: IOException) {
      // The session can do without, and a full disk may have room for the next line.
    }
  }

  /** Reads the log in [projectDir] while a session writes it, or after that. */
  class Reader(projectDir: File) : AutoCloseable {
    private val directory = File(projectDir, CleanCommand.STATE_DIR)
    private var place = Place(directory, 0)
    private val file
      get() = place.file

    private var open: SeekableByteChannel? = null
    private var lines = LineReader()

    /** Whether a session has ever run in the project. */
    val isThere: Boolean
      get() = Place.last(directory) != null

    /** All lines that have come since the last call, or since the session began. */
    fun next(): List<String> {
      val isFirst = open == null
      val current = open ?: open() ?: return emptyList()
      val older = place.older
      val new = if (isFirst && Files.exists(older)) Files.readAllLines(older) else mutableListOf()
      new += lines.from(Channels.newInputStream(current))
      if (isReplaced(current)) {
        new +=
            lines.from(Channels.newInputStream(current)) // The last ones before it was put aside.
        close()
        open()?.let { new += lines.from(Channels.newInputStream(it)) }
      }
      return new
    }

    private fun open(): SeekableByteChannel? =
        try {
          place = Place.last(directory) ?: place
          Files.newByteChannel(file).also { open = it }
        } catch (_: NoSuchFileException) {
          null
        }

    /**
     * There is another one at its place, or it began anew: either is shorter than what was read.
     */
    private fun isReplaced(current: SeekableByteChannel) =
        try {
          Files.size(file) < current.position()
        } catch (_: NoSuchFileException) {
          false // It is just being replaced.
        }

    override fun close() {
      open?.close()
      open = null
      lines = LineReader()
    }
  }

  companion object {
    private const val FILE = "session.log"
    private const val OLDER = ".1"
    private val NAME = Regex("session(?:\\.(\\d{1,9}))?\\.log(?:\\.1)?")

    /** Some 50,000 lines. */
    private const val LIMIT_BYTES = 5L shl 20

    /** Which log's file is called [name], or null when that is none. */
    private fun numberOf(name: String): Int? {
      val (number) = NAME.matchEntire(name)?.destructured ?: return null
      return number.ifEmpty { "0" }.toInt()
    }

    fun isOne(name: String): Boolean = numberOf(name) != null
  }
}

/** Makes lines of what somebody else is still writing. */
internal class LineReader {
  /** The beginning of a line whose end is still to come. */
  private val rest = ByteArrayOutputStream()

  /** All lines that [input] has the end of by now. It never waits for more. */
  fun from(input: InputStream): List<String> {
    val lines = mutableListOf<String>()
    while (input.available() > 0) {
      for (byte in input.readNBytes(input.available())) {
        if (byte == '\n'.code.toByte()) {
          lines += rest.toString(Charsets.UTF_8).removeSuffix("\r")
          rest.reset()
        } else rest.write(byte.toInt())
      }
    }
    return lines
  }
}
