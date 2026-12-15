package dev.propelmc.cli.world

import dev.propelmc.cli.propel.RequestBody
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermission

/**
 * A world directory as the tar that Propel packs it into: the same tree is always the same bytes,
 * whatever its times and owners, so its digest says whether a world has changed. **Mirrors
 * `resolve/world.rs` in Propel**, byte for byte, so that Propel finds a world it already has.
 *
 * Reading it walks the tree lazily. [ignored] leaves out files by name, which a tar that is sent to
 * Propel must not do.
 */
internal class WorldTar(private val root: Path, private val ignored: Set<String> = emptySet()) {

  /** One file or directory of the tree, as it was when the tree was listed. */
  private class Entry(
      val path: Path,
      val name: String,
      val directory: Boolean,
      val executable: Boolean,
      val size: Long,
  )

  fun body(): RequestBody {
    val entries = entries()
    val length = entries.sumOf { header(it).size + padded(it.size) } + END_BYTES
    return RequestBody(length) { open(entries) }
  }

  private fun open(entries: List<Entry>): InputStream {
    val parts = sequence {
      for (entry in entries) {
        yield(ByteArrayInputStream(header(entry)))
        if (entry.size > 0) {
          yield(ExactStream(entry.path, entry.size))
          yield(ByteArrayInputStream(ByteArray((padded(entry.size) - entry.size).toInt())))
        }
      }
      yield(ByteArrayInputStream(ByteArray(END_BYTES)))
    }
    return Parts(parts.iterator())
  }

  // ── The tree ────────────────────────────────────────────────────────

  private fun entries(): List<Entry> {
    if (!Files.isDirectory(root)) throw WorldException("$root is not a directory")
    return buildList { addTree(root, "") }
  }

  private fun MutableList<Entry>.addTree(directory: Path, prefix: String) {
    val children =
        Files.list(directory).use { list ->
          list.toList().filterNot { it.fileName.toString() in ignored }.sortedWith(BY_NAME)
        }
    for (child in children) {
      val attributes = Files.readAttributes(child, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
      val name = prefix + child.fileName
      when {
        attributes.isDirectory -> {
          add(Entry(child, name, directory = true, executable = false, size = 0))
          addTree(child, "$name/")
        }
        attributes.isRegularFile ->
            add(Entry(child, name, directory = false, isExecutable(child), attributes.size()))
        else ->
            // Propel unpacks it as root, where a link could point anywhere.
            throw WorldException("$child is neither a file nor a directory; copy its target in")
      }
    }
  }

  private fun isExecutable(file: Path): Boolean =
      Files.getFileAttributeView(file, PosixFileAttributeView::class.java, NOFOLLOW_LINKS)
          ?.readAttributes()
          ?.permissions()
          ?.contains(PosixFilePermission.OWNER_EXECUTE) ?: false

  // ── The format ──────────────────────────────────────────────────────

  /** The entry's header, after the one that carries a name too long for it. */
  private fun header(entry: Entry): ByteArray {
    val name = entry.name.toByteArray()
    val mode = if (entry.directory || entry.executable) MODE_EXECUTABLE else MODE_FILE
    val type = if (entry.directory) TYPE_DIRECTORY else TYPE_FILE
    val own = header(truncate(name), mode, entry.size, type)
    if (name.size <= NAME_BYTES) return own
    val long = name.copyOf(name.size + 1)
    return header(LONG_NAME.toByteArray(), MODE_FILE, long.size.toLong(), TYPE_LONG_NAME) +
        long.copyOf(padded(long.size.toLong()).toInt()) +
        own
  }

  private fun header(name: ByteArray, mode: Int, size: Long, type: Char): ByteArray {
    val block = ByteArray(BLOCK)
    fun octal(value: Long, at: Int, width: Int) {
      val digits = value.toString(OCTAL).padStart(width - 1, '0')
      if (digits.length >= width) throw WorldException("a file of $value bytes does not fit a tar")
      digits.toByteArray().copyInto(block, at)
    }
    name.copyInto(block)
    octal(mode.toLong(), AT_MODE, NUMBER_WIDTH)
    octal(0, AT_UID, NUMBER_WIDTH)
    octal(0, AT_GID, NUMBER_WIDTH)
    octal(size, AT_SIZE, LONG_NUMBER_WIDTH)
    octal(0, AT_MTIME, LONG_NUMBER_WIDTH)
    block[AT_TYPE] = type.code.toByte()
    MAGIC.toByteArray().copyInto(block, AT_MAGIC)
    // The checksum is of the header with spaces where the checksum goes.
    block.fill(' '.code.toByte(), AT_CHECKSUM, AT_CHECKSUM + NUMBER_WIDTH)
    val checksum = block.sumOf { it.toInt() and BYTE }
    octal(checksum.toLong(), AT_CHECKSUM, NUMBER_WIDTH)
    block[AT_CHECKSUM + NUMBER_WIDTH - 1] = 0
    return block
  }

  /** The start of [name] that fits, without half a character at its end. */
  private fun truncate(name: ByteArray): ByteArray {
    if (name.size <= NAME_BYTES) return name
    var end = NAME_BYTES
    while (name[end].toInt() and UTF8_MASK == UTF8_CONTINUATION) end--
    return name.copyOf(end)
  }

  private fun padded(size: Long): Long = (size + BLOCK - 1) / BLOCK * BLOCK

  /** Exactly [size] bytes of [file], which a server may be writing to. */
  private class ExactStream(private val file: Path, private val size: Long) : InputStream() {
    private val input = Files.newInputStream(file).buffered()
    private var read = 0L

    override fun read(): Int {
      val one = ByteArray(1)
      return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and BYTE
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
      val count = input.read(buffer, offset, length)
      if (count > 0) read += count
      if (if (count < 0) read != size else read > size) {
        throw WorldException("$file changed while it was read; stop the server that writes it")
      }
      return count
    }

    override fun close() = input.close()
  }

  /**
   * One stream after the other, each made once the one before it has ended. Unlike Java's
   * `SequenceInputStream`, closing it early opens none of the files that are left.
   */
  private class Parts(private val parts: Iterator<InputStream>) : InputStream() {
    private var current: InputStream? = null

    override fun read(): Int {
      val one = ByteArray(1)
      return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and BYTE
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
      if (length == 0) return 0
      while (true) {
        val part = current ?: if (parts.hasNext()) parts.next() else return -1
        current = part
        val count = part.read(buffer, offset, length)
        if (count >= 0) return count
        part.close()
        current = null
      }
    }

    override fun close() {
      current?.close()
    }
  }

  companion object {
    /** Names in the order of their bytes, as Propel sorts them. */
    val BY_NAME: Comparator<Path> = Comparator { a, b ->
      java.util.Arrays.compareUnsigned(
          a.fileName.toString().toByteArray(),
          b.fileName.toString().toByteArray(),
      )
    }

    private const val BLOCK = 512
    private const val END_BYTES = 2 * BLOCK
    private const val NAME_BYTES = 100
    private const val LONG_NAME = "././@LongLink"
    private const val MAGIC = "ustar  "

    private const val TYPE_FILE = '0'
    private const val TYPE_DIRECTORY = '5'
    private const val TYPE_LONG_NAME = 'L'
    private const val MODE_EXECUTABLE = 0x1ed // 0755
    private const val MODE_FILE = 0x1a4 // 0644

    private const val OCTAL = 8
    private const val NUMBER_WIDTH = 8
    private const val LONG_NUMBER_WIDTH = 12
    private const val AT_MODE = 100
    private const val AT_UID = 108
    private const val AT_GID = 116
    private const val AT_SIZE = 124
    private const val AT_MTIME = 136
    private const val AT_CHECKSUM = 148
    private const val AT_TYPE = 156
    private const val AT_MAGIC = 257

    private const val BYTE = 0xff
    private const val UTF8_MASK = 0xc0
    private const val UTF8_CONTINUATION = 0x80
  }
}

/** A world directory that cannot be used. The message is meant for the user. */
internal class WorldException(message: String) : IOException(message)
