package dev.propelmc.cli.session

import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/** The file with what a session says, and whoever reads along. */
internal class SessionLogTest {

  @TempDir lateinit var project: File
  private val state by lazy { File(project, ".propel") }

  @BeforeEach
  fun setUp() {
    state.mkdirs()
  }

  private fun read() = SessionLog.Reader(project).use { it.next() }

  @Test
  fun `it has what a session said, also after its end, until the next one begins`() {
    assertFalse(SessionLog.Reader(project).isThere)
    SessionLog(project).run {
      add("one")
      add("")
      add("zwölf → 12")
    }
    assertTrue(SessionLog.Reader(project).isThere)
    assertEquals(listOf("one", "", "zwölf → 12"), read())
    SessionLog(project).add("another session")
    assertEquals(listOf("another session"), read())
  }

  @Test
  fun `a reader goes on with what comes, but only with whole lines`() {
    val log = SessionLog(project)
    log.add("one")
    SessionLog.Reader(project).use { reader ->
      assertEquals(listOf("one"), reader.next())
      assertEquals(emptyList<String>(), reader.next())
      File(state, "session.log").appendText("tw")
      assertEquals(emptyList<String>(), reader.next())
      log.add("o")
      log.add("three")
      assertEquals(listOf("two", "three"), reader.next())
    }
  }

  @Test
  fun `it never takes more than two files of the size, and a reader misses nothing`() {
    val log = SessionLog(project, limitBytes = 100)
    val all = (1..60).map { "line number $it" }
    SessionLog.Reader(project).use { reader ->
      val read = all.chunked(4).flatMap { lines -> lines.forEach(log::add).let { reader.next() } }
      assertEquals(all, read)
    }
    val sizes = state.listFiles().orEmpty().associate { it.name to it.length() }
    assertEquals(setOf("session.log", "session.log.1"), sizes.keys)
    assertTrue(sizes.values.all { it <= 100 }, "$sizes")
    // Who comes now gets what is left, from both.
    val left = read()
    assertEquals(all.takeLast(left.size), left)
    assertTrue(left.size > 6, "$left")

    SessionLog(project)
    assertEquals(setOf("session.log"), state.list().orEmpty().toSet())
  }

  /** On Windows, a program can have a file for itself. Here, a directory stands in for that. */
  @Test
  fun `where the last one cannot be cleared, there is a new one, and that is the one to read`() {
    fun names() = state.list().orEmpty().sorted()
    File(state, "session.log.1/in-use").mkdirs()
    SessionLog(project).add("one")
    assertEquals(listOf("one"), read())
    assertEquals(listOf("session.1.log", "session.log.1"), names())
    SessionLog(project).add("two")
    assertEquals(listOf("two"), read())
    assertEquals(listOf("session.1.log", "session.log.1"), names())

    File(state, "session.1.log.1/in-use").mkdirs()
    SessionLog(project).add("three")
    assertTrue(File(state, "session.2.log").isFile, "${names()}")
    assertEquals(listOf("three"), read())

    for (name in names()) if (name.endsWith(".1")) File(state, name).deleteRecursively()
    SessionLog(project).add("four")
    assertEquals(listOf("session.log"), names())
    assertEquals(listOf("four"), read())
  }

  @Test
  fun `a line that is longer than a file may be gets one of its own`() {
    val log = SessionLog(project, limitBytes = 10)
    listOf("a", "b".repeat(30), "c").forEach(log::add)
    assertEquals(listOf("b".repeat(30), "c"), read())
  }

  @Test
  fun `a session goes on when the log cannot be written to`() {
    val log = SessionLog(project)
    log.add("one")
    state.deleteRecursively()
    log.add("two")
    assertFalse(SessionLog.Reader(project).isThere)
    Files.createDirectory(state.toPath())
    log.add("three")
    assertEquals(listOf("three"), read())
  }

  @Test
  fun `the lines of a program are whole ones, whatever comes at a time`() {
    val lines = LineReader()
    fun from(text: ByteArray) = lines.from(ByteArrayInputStream(text))
    val umlaut = "ü\r\n".toByteArray()
    assertEquals(listOf("a"), from("a\nb".toByteArray()))
    assertEquals(emptyList<String>(), from(umlaut.copyOf(1)))
    assertEquals(listOf("bü"), from(umlaut.copyOfRange(1, umlaut.size)))
  }
}
