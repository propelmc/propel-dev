package dev.propelmc.companion.sync

import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/** Files that somebody writes to while they are copied. */
internal class SteadyCopyTest {

  @TempDir lateinit var temp: File
  private val data
    get() = File(temp, "data")

  private val copy = SteadyCopy(pauseMs = 1) { room }
  private var room = Long.MAX_VALUE
  private var takes = 0

  private fun write(name: String, text: String) =
      File(data, name).apply {
        parentFile.mkdirs()
        writeText(text)
      }

  private fun stamp(text: String) = stampOf(text.byteInputStream())

  /** Calls [meanwhile] before each file is read. */
  private fun take(
      vararg known: Pair<String, String>,
      meanwhile: () -> Unit = {},
  ): Map<String, String?>? =
      copy
          .take(
              known.toMap().mapValues { stamp(it.value) },
              File(temp, "copy-${takes++}"),
              meanwhile,
          ) {
            Found().apply { add("p", data.toPath()) }
          }
          ?.mapValues { (_, file: Path?) -> file?.let(Files::readString) }

  @Test
  fun `copies what differs, and nothing of what does not`() {
    write("a", "old")
    write("sub/b", "new")
    write("sub/c", "also new")

    assertEquals(
        mapOf("p/a" to null, "p/sub/b" to "new", "p/sub/c" to "also new"),
        take("p/a" to "old", "p/sub/b" to "before"),
    )
  }

  @Test
  fun `files that change meanwhile are taken again, all as they were at one moment`() {
    write("a.db", "1")
    write("a.db-wal", "1")
    var reads = 0

    // Somebody writes to both after the first was read.
    val taken = take {
      if (++reads == 2) {
        write("a.db", "second")
        write("a.db-wal", "second")
      }
    }

    assertEquals(mapOf("p/a.db" to "second", "p/a.db-wal" to "second"), taken)
  }

  @Test
  fun `one that comes or goes meanwhile counts as a change`() {
    write("a", "1")
    write("b", "1")
    var reads = 0

    val taken = take {
      if (++reads == 1) {
        File(data, "b").delete()
        write("c", "1")
      }
    }

    assertEquals(mapOf("p/a" to "1", "p/c" to "1"), taken)
  }

  @Test
  fun `files that change all the time are left for another time`() {
    write("a", "1")
    var reads = 0

    assertNull(take { write("a", "x".repeat(++reads)) })
    assertEquals(mapOf("p/a" to "xxx"), take())
  }

  @Test
  fun `a file that was not touched since is not read again`() {
    val file = write("a", "old")
    val longAgo = FileTime.fromMillis(1_000_000)
    Files.setLastModifiedTime(file.toPath(), longAgo)
    assertEquals(mapOf("p/a" to null), take("p/a" to "old"))

    // As only a test would: other content that looks the same from outside.
    file.writeText("new")
    Files.setLastModifiedTime(file.toPath(), longAgo)
    assertEquals(mapOf("p/a" to null), take("p/a" to "old"))

    Files.setLastModifiedTime(file.toPath(), FileTime.fromMillis(2_000_000))
    assertEquals(mapOf("p/a" to "new"), take("p/a" to "old"))
  }

  @Test
  fun `one that changed just now is not remembered`() {
    val file = write("a", "old")
    val now = Files.getLastModifiedTime(file.toPath())
    assertEquals(mapOf("p/a" to null), take("p/a" to "old"))

    file.writeText("new")
    Files.setLastModifiedTime(file.toPath(), now)

    assertEquals(mapOf("p/a" to "new"), take("p/a" to "old"))
  }

  @Test
  fun `files that there is no room for are left alone, and what was copied of them is gone`() {
    write("a", "12345")
    write("b", "12345")
    room = 9

    assertNull(take())
    assertEquals(emptyList<String>(), temp.list().orEmpty().filter { it.startsWith("copy") })
    assertEquals(mapOf("p/a" to null, "p/b" to "12345"), take("p/a" to "12345"))
  }

  @Test
  fun `ends when nobody waits for it`() {
    write("a", "1")

    assertThrows(IllegalStateException::class.java) { take { error("stopped") } }
  }
}
