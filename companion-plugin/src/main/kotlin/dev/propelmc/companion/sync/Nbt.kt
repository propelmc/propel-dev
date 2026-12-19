package dev.propelmc.companion.sync

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/**
 * Minecraft's own file format, as far as a `level.dat` needs it: a tree of tags, compressed. The
 * server's classes for it have other names in every version.
 *
 * A tag is the Kotlin value it stands for: a number by its type, a [String], a [ByteArray], an
 * [IntArray], a [LongArray], a [List] of one type of tag, or a [Map] for a compound.
 */
internal object Nbt {
  private const val END = 0
  private const val BYTE = 1
  private const val SHORT = 2
  private const val INT = 3
  private const val LONG = 4
  private const val FLOAT = 5
  private const val DOUBLE = 6
  private const val BYTES = 7
  private const val STRING = 8
  private const val LIST = 9
  private const val COMPOUND = 10
  private const val INTS = 11
  private const val LONGS = 12

  /** As Minecraft limits it, so that a damaged file cannot exhaust the stack. */
  private const val MAX_DEPTH = 512

  /** Far more than any `level.dat` has, and little enough to make room for before it is read. */
  private const val MAX_LENGTH = 1 shl 20

  /** The compound in [file]. Throws an [IOException] for one that is damaged. */
  fun read(file: File): Map<String, Any> =
      DataInputStream(GZIPInputStream(file.inputStream()).buffered()).use { input ->
        if (input.read() != COMPOUND) throw IOException("${file.name} holds no compound")
        input.readUTF() // The name of the root, which is empty.
        try {
          input.compound(depth = 0)
        } catch (e: EOFException) {
          throw IOException("${file.name} is cut short", e)
        }
      }

  fun write(root: Map<String, Any>, out: OutputStream) {
    DataOutputStream(GZIPOutputStream(out).buffered()).use { output ->
      output.writeByte(COMPOUND)
      output.writeUTF("")
      output.payload(root)
    }
  }

  private fun DataInputStream.compound(depth: Int): Map<String, Any> {
    if (depth > MAX_DEPTH) throw IOException("tags are nested too deep")
    return buildMap {
      while (true) {
        val type = readUnsignedByte()
        if (type == END) break
        put(readUTF(), payload(type, depth))
      }
    }
  }

  private fun DataInputStream.payload(type: Int, depth: Int): Any =
      when (type) {
        BYTE -> readByte()
        SHORT -> readShort()
        INT -> readInt()
        LONG -> readLong()
        FLOAT -> readFloat()
        DOUBLE -> readDouble()
        BYTES -> ByteArray(length()).also(::readFully)
        STRING -> readUTF()
        LIST -> list(depth + 1)
        COMPOUND -> compound(depth + 1)
        INTS -> IntArray(length()) { readInt() }
        LONGS -> LongArray(length()) { readLong() }
        else -> throw IOException("unknown type of tag: $type")
      }

  private fun DataInputStream.list(depth: Int): List<Any> {
    if (depth > MAX_DEPTH) throw IOException("tags are nested too deep")
    val type = readUnsignedByte()
    val length = readInt()
    if (type == END && length > 0) throw IOException("a list of nothing with $length entries")
    return buildList { repeat(length) { add(payload(type, depth)) } }
  }

  private fun DataInputStream.length(): Int =
      readInt().also { if (it !in 0..MAX_LENGTH) throw IOException("an array of $it entries") }

  private fun DataOutputStream.payload(tag: Any) {
    when (tag) {
      is Byte -> writeByte(tag.toInt())
      is Short -> writeShort(tag.toInt())
      is Int -> writeInt(tag)
      is Long -> writeLong(tag)
      is Float -> writeFloat(tag)
      is Double -> writeDouble(tag)
      is String -> writeUTF(tag)
      is Map<*, *> -> compound(tag)
      else -> sequence(tag)
    }
  }

  private fun DataOutputStream.compound(tags: Map<*, *>) {
    for ((name, value) in tags) {
      writeByte(typeOf(checkNotNull(value)))
      writeUTF(name as String)
      payload(value)
    }
    writeByte(END)
  }

  private fun DataOutputStream.sequence(tag: Any) {
    when (tag) {
      is ByteArray -> {
        writeInt(tag.size)
        write(tag)
      }
      is IntArray -> {
        writeInt(tag.size)
        tag.forEach(::writeInt)
      }
      is LongArray -> {
        writeInt(tag.size)
        tag.forEach(::writeLong)
      }
      is List<*> -> {
        writeByte(tag.firstOrNull()?.let(::typeOf) ?: END)
        writeInt(tag.size)
        tag.forEach { payload(checkNotNull(it)) }
      }
      else -> error("no tag for a ${tag.javaClass.name}")
    }
  }

  private fun typeOf(tag: Any): Int =
      when (tag) {
        is Byte -> BYTE
        is Short -> SHORT
        is Int -> INT
        is Long -> LONG
        is Float -> FLOAT
        is Double -> DOUBLE
        is ByteArray -> BYTES
        is String -> STRING
        is List<*> -> LIST
        is Map<*, *> -> COMPOUND
        is IntArray -> INTS
        is LongArray -> LONGS
        else -> error("no tag for a ${tag.javaClass.name}")
      }
}
