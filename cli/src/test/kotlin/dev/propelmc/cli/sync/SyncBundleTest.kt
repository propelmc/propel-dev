package dev.propelmc.cli.sync

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.HexFormat
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

/** Twin of the companion's `SyncBundleTest`: the bytes in [GOLDEN] are the same in both. */
class SyncBundleTest {

  private class Received : BundleReader.Target {
    val files = linkedMapOf<String, ByteArrayOutputStream>()
    val deleted = mutableListOf<String>()

    override fun open(path: String): OutputStream =
        ByteArrayOutputStream().also { files[path] = it }

    override fun deleted(path: String) {
      deleted += path
    }
  }

  private fun bundle(write: BundleWriter.() -> Unit): ByteArray {
    val out = ByteArrayOutputStream()
    BundleWriter(out).apply(write).finish()
    return out.toByteArray()
  }

  private fun read(bundle: ByteArray) =
      Received().also { BundleReader(bundle.inputStream()).read(it) }

  /** A bundle with the entries that [write] makes by hand. */
  private fun forged(write: DataOutputStream.() -> Unit): ByteArray {
    val out = ByteArrayOutputStream()
    DataOutputStream(GZIPOutputStream(out)).use(write)
    return out.toByteArray()
  }

  @Test
  fun `the format is the one both modules know`() {
    val written = bundle {
      file("world/a", "hello".byteInputStream())
      deleted("ops.json")
    }

    val plain = GZIPInputStream(written.inputStream()).readBytes()
    assertEquals(GOLDEN, HexFormat.of().formatHex(plain))
    val read = read(forged { write(HexFormat.of().parseHex(GOLDEN)) })
    assertEquals("hello", read.files.getValue("world/a").toString(Charsets.UTF_8))
    assertEquals(listOf("ops.json"), read.deleted)
  }

  @Test
  fun `files of any size arrive as they were`() {
    val contents =
        listOf(0, 1, 65_536, 200_000).associate { "world/$it" to ByteArray(it) { i -> i.toByte() } }
    val stamps = mutableMapOf<String, FileStamp>()
    val bundle = bundle {
      for ((path, content) in contents) stamps[path] = file(path, content.inputStream())
    }

    val target = Received()
    assertEquals(stamps, BundleReader(bundle.inputStream()).read(target))

    for ((path, content) in contents) {
      assertArrayEquals(content, target.files.getValue(path).toByteArray())
      assertEquals(stampOf(content.inputStream()), stamps[path])
    }
  }

  @Test
  fun `content that comes in dribs and drabs is whole`() {
    val slow =
        object : InputStream() {
          private var left = 10
          private var pause = false

          override fun read() = error("one byte at a time is not asked for")

          override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            pause = !pause
            if (pause) return 0
            if (left == 0) return -1
            buffer[offset] = left--.toByte()
            return 1
          }
        }

    val stamp = FileStamp(10, stampOf(ByteArray(10) { (10 - it).toByte() }.inputStream()).crc32)
    bundle { assertEquals(stamp, file("a", slow)) }
  }

  @Test
  fun `a writer refuses an unsafe path`() {
    assertThrows(UnsafePathException::class.java) { bundle { file("../x", "".byteInputStream()) } }
    assertThrows(UnsafePathException::class.java) { bundle { deleted("/x") } }
  }

  @ParameterizedTest
  @ValueSource(strings = ["../../etc/passwd", "/etc/passwd", "C:/x", "world/../../x", "a\u0000b"])
  fun `a reader never opens an unsafe path`(path: String) {
    val file = forged {
      writeByte(1)
      writeUTF(path)
    }
    val deletion = forged {
      writeByte(2)
      writeUTF(path)
    }
    for (bundle in listOf(file, deletion)) {
      val target = Received()
      assertThrows(UnsafePathException::class.java) {
        BundleReader(bundle.inputStream()).read(target)
      }
      assertTrue(target.files.isEmpty() && target.deleted.isEmpty())
    }
  }

  private fun failure(bundle: ByteArray) =
      assertThrows(IOException::class.java) { read(bundle) }.message

  @Test
  fun `damage does not go unnoticed`() {
    fun DataOutputStream.file(path: String, length: Int, crc: Int) {
      writeByte(1)
      writeUTF(path)
      writeInt(length)
      write(ByteArray(length.coerceIn(0, 10)))
      writeInt(0)
      writeInt(crc)
    }
    val crc = stampOf(ByteArray(3).inputStream()).crc32.toInt()

    assertEquals("\"a\" was damaged on its way", failure(forged { file("a", 3, crc + 1) }))
    assertEquals(
        "\"a\" came twice",
        failure(
            forged {
              file("a", 3, crc)
              file("a", 3, crc)
            }
        ),
    )
    assertEquals("unknown entry 9 in a bundle", failure(forged { writeByte(9) }))
    assertEquals("a chunk of -1 bytes in a bundle", failure(forged { file("a", -1, 0) }))
    assertEquals("a chunk of 99999 bytes in a bundle", failure(forged { file("a", 99_999, 0) }))
    assertEquals(
        "a bundle goes on after its end",
        failure(
            forged {
              writeByte(0)
              writeByte(0)
            }
        ),
    )
  }

  @Test
  fun `a bundle cut short anywhere is an error`() {
    val whole = bundle { file("a", "some text".byteInputStream()) }

    for (length in whole.indices) {
      assertThrows(IOException::class.java, { read(whole.copyOf(length)) }, "$length bytes")
    }
    read(whole)
  }

  private companion object {
    /** `world/a` with "hello", `ops.json` deleted, the end. */
    const val GOLDEN =
        "01" +
            "0007776f726c642f61" +
            "00000005" +
            "68656c6c6f" +
            "00000000" +
            "3610a686" +
            "02" +
            "00086f70732e6a736f6e" +
            "00"
  }
}
