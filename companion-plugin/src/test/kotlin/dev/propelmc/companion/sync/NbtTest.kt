package dev.propelmc.companion.sync

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.zip.GZIPOutputStream
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class NbtTest {

  @TempDir lateinit var directory: File

  private fun file(write: (ByteArrayOutputStream) -> Unit): File =
      File(directory, "a.dat").apply {
        writeBytes(ByteArrayOutputStream().also(write).toByteArray())
      }

  private fun compressed(vararg bytes: Int) = file { out ->
    GZIPOutputStream(out).use { gzip -> bytes.forEach(gzip::write) }
  }

  @Test
  fun `every type of tag comes back as it was`() {
    val arrays =
        mapOf(
            "bytes" to byteArrayOf(1, -1),
            "ints" to intArrayOf(1, -1),
            "longs" to longArrayOf(1, Long.MIN_VALUE),
        )
    val others =
        mapOf(
            "byte" to 1.toByte(),
            "short" to (-2).toShort(),
            "int" to 3,
            "long" to 4L,
            "float" to 0.5f,
            "double" to -0.25,
            "text" to "Wörld",
            "list" to listOf("a", "b"),
            "nothing" to emptyList<Any>(),
            "compounds" to listOf(mapOf("x" to 1), emptyMap()),
        )

    val read = Nbt.read(file { Nbt.write(mapOf("Data" to others + arrays), it) })

    val data = read["Data"] as Map<*, *>
    assertEquals(others, data - arrays.keys)
    assertArrayEquals(byteArrayOf(1, -1), data["bytes"] as ByteArray)
    assertArrayEquals(intArrayOf(1, -1), data["ints"] as IntArray)
    assertArrayEquals(longArrayOf(1, Long.MIN_VALUE), data["longs"] as LongArray)
  }

  @Test
  fun `reads what Minecraft writes`() {
    // A compound without a name, with the byte `b` in it.
    assertEquals(mapOf("b" to 7.toByte()), Nbt.read(compressed(10, 0, 0, 1, 0, 1, 'b'.code, 7, 0)))
  }

  @Test
  fun `a damaged file is refused, and why`() {
    fun problemOf(vararg bytes: Int) =
        assertThrows(IOException::class.java) { Nbt.read(compressed(*bytes)) }.message!!

    assertTrue("holds no compound" in problemOf(1, 0, 0, 7))
    assertTrue("is cut short" in problemOf(10, 0, 0, 1, 0, 1))
    assertTrue("unknown type of tag: 99" in problemOf(10, 0, 0, 99, 0, 1, 'x'.code))
    assertTrue("-1 entries" in problemOf(10, 0, 0, 11, 0, 1, 'x'.code, 255, 255, 255, 255))
  }

  @Test
  fun `what is no such file at all is refused`() {
    assertThrows(IOException::class.java) { Nbt.read(file { it.write("level".toByteArray()) }) }
  }
}
