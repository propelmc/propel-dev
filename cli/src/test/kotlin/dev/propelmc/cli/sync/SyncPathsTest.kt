package dev.propelmc.cli.sync

import java.io.File
import java.nio.file.Files
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

/** Twin of the companion's `SyncPathsTest`. */
class SyncPathsTest {

  @TempDir lateinit var root: File

  @ParameterizedTest
  @ValueSource(strings = ["ops.json", "world/region/r.-1.0.mca", "a b/ü.txt", "..a/b..", ".hidden"])
  fun `takes a plain relative path`(path: String) {
    assertEquals(File(root, path), SyncPaths.resolve(root, path))
  }

  @ParameterizedTest
  @ValueSource(
      strings =
          [
              "",
              "/etc/passwd",
              "//server/share",
              "..",
              "../up",
              "world/../../up",
              "world/..",
              ".",
              "world/./x",
              "world//x",
              "world/",
              "C:/Windows",
              "c:evil",
              "world/x:stream",
              "world\\..\\up",
              "\\\\server\\share",
              "world/a\u0000b",
          ]
  )
  fun `refuses everything that could lead elsewhere`(path: String) {
    assertFalse(SyncPaths.isSafe(path))
    val e = assertThrows(UnsafePathException::class.java) { SyncPaths.resolve(root, path) }
    assertFalse(e.message!!.any(Char::isISOControl), "a message is printed to a terminal")
  }

  @Test
  fun `each plugin's data is a root of its own`() {
    assertEquals("world", SyncPaths.rootOf("world/region/r.0.0.mca"))
    assertEquals("ops.json", SyncPaths.rootOf("ops.json"))
    assertEquals("plugins/Shop", SyncPaths.rootOf("plugins/Shop/lang/en.yml"))
    assertEquals("plugins/Shop", SyncPaths.rootOf("plugins/Shop"))
    assertEquals("plugins", SyncPaths.rootOf("plugins"))
    assertEquals("server/bluemap", SyncPaths.rootOf("server/bluemap/web/index.html"))
    assertEquals("dimensions/minecraft/arena", SyncPaths.rootOf("dimensions/minecraft/arena/a/b"))
  }

  @Test
  fun `a name is one directory's`() {
    assertTrue(SyncPaths.isName("My Plugin"))
    for (name in listOf("", "..", "a/b", "a\\b")) assertFalse(SyncPaths.isName(name), name)
  }

  @Test
  fun `refuses a path no file could have`() {
    assertFalse(SyncPaths.isSafe("a".repeat(5_000)))
  }

  @Test
  fun `never goes through a link, wherever it leads`() {
    assumeFalse(System.getProperty("os.name").startsWith("Windows"))
    val outside = File(root, "outside").apply { mkdirs() }
    val inside = File(root, "inside").apply { mkdirs() }
    Files.createSymbolicLink(File(inside, "dir").toPath(), outside.toPath())
    Files.createSymbolicLink(File(inside, "file").toPath(), File(outside, "new").toPath())

    for (path in listOf("dir/x", "dir", "file")) {
      assertThrows(UnsafePathException::class.java) { SyncPaths.resolve(inside, path) }
    }
    assertTrue(SyncPaths.resolve(inside, "other/x").path.endsWith("x"))
  }
}
