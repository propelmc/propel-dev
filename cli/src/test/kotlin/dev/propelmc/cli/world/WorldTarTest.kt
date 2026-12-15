package dev.propelmc.cli.world

import dev.propelmc.cli.propel.Blob
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.nio.file.attribute.PosixFilePermissions
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class WorldTarTest {

  @TempDir lateinit var root: Path

  private val windows = System.getProperty("os.name").startsWith("Windows")

  private fun write(path: String, bytes: ByteArray, mode: String? = null): Path {
    val file = root.resolve(path)
    Files.createDirectories(file.parent)
    Files.write(file, bytes)
    if (mode != null) Files.setPosixFilePermissions(file, PosixFilePermissions.fromString(mode))
    return file
  }

  private fun write(path: String, text: String, mode: String? = null) =
      write(path, text.toByteArray(), mode)

  private fun digest(ignored: Set<String> = emptySet()) = Blob.of(WorldTar(root, ignored).body())

  // ── The format ──────────────────────────────────────────────────────

  @Test
  fun `packs a world into the very bytes Propel packs it into`() {
    assumeFalse(windows, "the tree has an executable")
    write("a/c", "one")
    write("a.b", "two")
    write("a-b", "three", "rw-------")
    write("run.sh", "#!/bin/sh\n", "rwxr-xr-x")
    Files.createDirectory(root.resolve("empty"))
    write("region/r.0.0.mca", "x")
    write("ünï.txt", "é")
    write("zeros", ByteArray(1_500))
    write("a/${"n".repeat(60)}/${"n".repeat(60)}/deep.txt", "long")
    write("m".repeat(98), "ninety")
    write("m".repeat(98) + "ab", "hundred")
    write("m".repeat(98) + "abc", "hundredone")

    // What `propel build` stored for this very tree as its `[world]`.
    assertEquals(
        "8274f88a8e91f8c4c575d3dcaa9aa77fc1427c9121e0de73e790e4270df931d6",
        digest().sha256,
    )
  }

  @Test
  fun `says how long it is before it is read`() {
    write("level.dat", ByteArray(513))
    write("region/${"r".repeat(120)}", "x")

    val body = WorldTar(root).body()

    assertEquals(body.length, body.open().use { it.readBytes() }.size.toLong())
  }

  @Test
  fun `is the same read byte by byte`() {
    write("level.dat", byteArrayOf(0, -1, 127, -128))
    Files.createDirectory(root.resolve("data"))
    val body = WorldTar(root).body()

    val out = ByteArrayOutputStream()
    body.open().use { input ->
      assertEquals(0, input.read(ByteArray(0)))
      generateSequence { input.read().takeIf { it >= 0 } }.forEach(out::write)
    }

    assertArrayEquals(body.open().use { it.readBytes() }, out.toByteArray())
  }

  // ── What its digest says ────────────────────────────────────────────

  @Test
  fun `times say nothing, and content, names and places do`() {
    val file = write("region/r.0.0.mca", "x")
    val first = digest().sha256

    Files.setLastModifiedTime(file, FileTime.fromMillis(1_000))
    assertEquals(first, digest().sha256)

    Files.writeString(file, "y")
    val changed = digest().sha256
    assertNotEquals(first, changed)

    Files.move(file, file.resolveSibling("r.0.1.mca"))
    assertNotEquals(changed, digest().sha256)
  }

  @Test
  fun `ignored names are left out wherever they are`() {
    write("level.dat", "x")
    val first = digest().sha256
    write("session.lock", "a")
    write("sub/session.lock", "b")

    assertNotEquals(first, digest().sha256)
    Files.delete(root.resolve("sub/session.lock"))
    Files.delete(root.resolve("sub"))
    assertEquals(first, digest(setOf("session.lock")).sha256)
  }

  // ── Refusals ────────────────────────────────────────────────────────

  @Test
  fun `a link is refused by name`() {
    assumeFalse(windows, "links take a privilege there")
    Files.createSymbolicLink(root.resolve("link"), Path.of("/etc/hosts"))

    val e = assertThrows(WorldException::class.java) { WorldTar(root).body() }
    assertTrue(e.message!!.contains("link is neither a file nor a directory"), e.message)
  }

  @Test
  fun `a file in the world's place is refused`() {
    val file = write("world", "x")
    assertThrows(WorldException::class.java) { WorldTar(file).body() }
  }

  @Test
  fun `a file that changes while it is sent breaks the body off`() {
    val file = write("level.dat", ByteArray(100_000))
    val body = WorldTar(root).body()

    for (size in listOf(50_000, 200_000)) {
      Files.write(file, ByteArray(size))
      val e = assertThrows(WorldException::class.java) { body.open().use { it.readBytes() } }
      assertTrue(e.message!!.contains("changed while it was read"), e.message)
    }
  }

  @Test
  fun `closing it early opens nothing more`() {
    write("a", "x")
    val later = write("b", "x")
    val input = WorldTar(root).body().open()
    input.read()
    Files.delete(later)

    input.close()
  }
}
