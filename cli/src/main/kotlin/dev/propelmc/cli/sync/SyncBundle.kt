package dev.propelmc.cli.sync

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.CRC32
import java.util.zip.Deflater
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/*
 * Many files in one stream, compressed as a whole. Mirror of the companion's `SyncBundle.kt`; a
 * change here is one of the protocol and raises its version.
 *
 *   entry   := FILE path chunk* 0 crc32 | DELETED path
 *   bundle  := gzip( entry* END )
 *
 * A file comes in chunks because it can grow while it is read: a live server writes to it.
 */

/** What a file holds, by size and CRC32: enough to tell whether it has changed. */
internal data class FileStamp(val size: Long, val crc32: Long)

private const val ENTRY_END = 0
private const val ENTRY_FILE = 1
private const val ENTRY_DELETED = 2
private const val BUFFER = 1 shl 16

/** Writes a bundle to [out]. [finish] completes it and leaves [out] open. */
internal class BundleWriter(out: OutputStream) {
  private val gzip = PlainGzip(out)
  private val data = DataOutputStream(gzip)
  private val buffer = ByteArray(BUFFER)

  /** Adds [content] as [path] and says what was read. Does not close [content]. */
  fun file(path: String, content: InputStream): FileStamp {
    data.writeByte(ENTRY_FILE)
    data.writeUTF(SyncPaths.requireSafe(path))
    val crc = CRC32()
    var size = 0L
    var count = content.read(buffer)
    while (count >= 0) {
      if (count > 0) { // A chunk of nothing would end the file.
        data.writeInt(count)
        data.write(buffer, 0, count)
        crc.update(buffer, 0, count)
        size += count
      }
      count = content.read(buffer)
    }
    data.writeInt(0)
    data.writeInt(crc.value.toInt())
    return FileStamp(size, crc.value)
  }

  fun deleted(path: String) {
    data.writeByte(ENTRY_DELETED)
    data.writeUTF(SyncPaths.requireSafe(path))
  }

  fun finish() {
    data.writeByte(ENTRY_END)
    data.flush()
    gzip.finish()
    gzip.flush()
  }

  /**
   * Worlds and jars are compressed already, and what this writes goes no further than a server on
   * this machine, so to compress it again only costs time. The companion does so nevertheless, at
   * the fastest level: it holds its bundle in the server's memory until it is sent.
   */
  private class PlainGzip(out: OutputStream) : GZIPOutputStream(out, BUFFER) {
    init {
      def.setLevel(Deflater.NO_COMPRESSION)
    }
  }
}

/** Reads a bundle. Nothing that comes out of it has been trusted: see [read]. */
internal class BundleReader(input: InputStream) {
  private val data = DataInputStream(GZIPInputStream(input, BUFFER))

  /** What to do with the entries. [open] is asked for a place to write each file to. */
  interface Target {
    fun open(path: String): OutputStream

    fun deleted(path: String)
  }

  /**
   * Hands every entry to [target] and returns what each file held. Throws an [IOException] for a
   * path that leaves its root, a file that does not match its checksum and a bundle cut short, and
   * then nothing that was written so far may be used.
   */
  fun read(target: Target): Map<String, FileStamp> {
    val files = linkedMapOf<String, FileStamp>()
    while (true) {
      when (val kind = data.readUnsignedByte()) {
        ENTRY_END -> {
          requireEnd()
          return files
        }
        ENTRY_FILE -> {
          val (path, stamp) = readFile(target)
          if (files.put(path, stamp) != null) throw IOException("\"$path\" came twice")
        }
        ENTRY_DELETED -> target.deleted(SyncPaths.requireSafe(data.readUTF()))
        else -> throw IOException("unknown entry $kind in a bundle")
      }
    }
  }

  /** Reads on into the checksum of the compressed stream, which is only checked there. */
  private fun requireEnd() {
    if (data.read() >= 0) throw IOException("a bundle goes on after its end")
  }

  private fun readFile(target: Target): Pair<String, FileStamp> {
    val path = SyncPaths.requireSafe(data.readUTF())
    val stamp = target.open(path).use(::copyFile)
    if (data.readInt() != stamp.crc32.toInt()) throw IOException("\"$path\" was damaged on its way")
    return path to stamp
  }

  private fun copyFile(out: OutputStream): FileStamp {
    val buffer = ByteArray(BUFFER)
    val crc = CRC32()
    var size = 0L
    while (true) {
      val count = data.readInt()
      if (count == 0) return FileStamp(size, crc.value)
      if (count < 0 || count > buffer.size) throw IOException("a chunk of $count bytes in a bundle")
      data.readFully(buffer, 0, count)
      out.write(buffer, 0, count)
      crc.update(buffer, 0, count)
      size += count
    }
  }
}

/** Reads [input] for its stamp. */
internal fun stampOf(input: InputStream): FileStamp {
  val buffer = ByteArray(BUFFER)
  val crc = CRC32()
  var size = 0L
  while (true) {
    val count = input.read(buffer)
    if (count < 0) return FileStamp(size, crc.value)
    crc.update(buffer, 0, count)
    size += count
  }
}
