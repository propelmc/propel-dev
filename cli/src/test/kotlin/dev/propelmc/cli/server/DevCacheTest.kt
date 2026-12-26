package dev.propelmc.cli.server

import dev.propelmc.cli.propel.Blob
import dev.propelmc.cli.propel.PropelEnvironment
import dev.propelmc.cli.propel.ResolvedPlugin
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.FileTime
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class DevCacheTest {

  /**
   * They get it from `build.gradle.kts`, and so do the programs that they start. Without it, each
   * run of the tests writes into the home of whoever runs them.
   */
  @Test
  fun `the tests have a Propel home of their own`() {
    val home = checkNotNull(PropelEnvironment().home())
    assertTrue(home.startsWith(Path.of("build").toAbsolutePath()), "$home")
  }

  // ── What several threads of a session remember ──────────────────────

  @Test
  fun `nobody puts back what another thread has remembered`() {
    val start = CountDownLatch(1)
    val writers =
        (1..WRITERS).map {
          thread {
            start.await()
            cache.snapshotIds.remember("d$it", "snp_$it")
          }
        }
    start.countDown()
    writers.forEach { it.join() }
    val found = (1..WRITERS).map { DevCache(directory).snapshotIds.find("d$it") }
    assertEquals((1..WRITERS).map { "snp_$it" }, found)
  }

  @Test
  fun `a snapshot that is gone is forgotten, but not the one that came after it`() {
    cache.snapshotIds.remember("a", "snp_1")
    cache.snapshotIds.remember("b", "snp_2")
    cache.snapshotIds.forget("a", "snp_1")
    cache.snapshotIds.forget("b", "snp_1")
    cache.snapshotIds.forget("c", "snp_1")
    assertNull(DevCache(directory).snapshotIds.find("a"))
    assertEquals("snp_2", DevCache(directory).snapshotIds.find("b"))
  }

  @TempDir lateinit var home: Path
  private val directory by lazy { home.resolve("dev-cache") }
  private val cache by lazy { DevCache(directory) }

  private val jar = "a jar".toByteArray()
  private val digest = Blob.of(jar).sha256

  private fun files(): List<String> =
      Files.walk(directory).use { all ->
        all.filter(Files::isRegularFile).map { directory.relativize(it).toString() }.toList()
      }

  // ── Blobs ───────────────────────────────────────────────────────────

  @Test
  fun `a blob is downloaded once`() {
    assertNull(cache.blobs.find(digest))
    val file = cache.blobs.get(digest) { it.write(jar) }
    assertEquals("a jar", Files.readString(file))
    assertEquals(directory.resolve("blobs/$digest.jar"), file)
    assertEquals(file, DevCache(directory).blobs.get(digest) { error("it is here") })
    assertEquals(file, cache.blobs.find(digest))
  }

  @Test
  fun `nothing is put in place that is not the blob, and nothing else is left`() {
    val wrong =
        assertThrows(IOException::class.java) {
          cache.blobs.get(digest) { it.write(byteArrayOf(1)) }
        }
    assertTrue("expected sha256:$digest" in wrong.message!!, wrong.message)
    assertThrows(IOException::class.java) {
      cache.blobs.get(digest) {
        it.write(jar)
        throw IOException("the connection broke")
      }
    }
    assertNull(cache.blobs.find(digest))
    assertEquals(emptyList<String>(), files())
  }

  @Test
  fun `a blob that somebody has changed is downloaded again`() {
    val file = cache.blobs.get(digest) { it.write(jar) }
    Files.writeString(file, "something else")
    assertNull(cache.blobs.find(digest))
    cache.blobs.get(digest) { it.write(jar) }
    assertEquals("a jar", Files.readString(file))
  }

  @Test
  fun `whoever has a file from here can ask whether it is still the one`() {
    val file = cache.blobs.get(digest) { it.write(jar) }
    assertTrue(cache.blobs.isSound(file))
    Files.writeString(file, "something else")
    assertFalse(cache.blobs.isSound(file))
    Files.delete(file)
    assertFalse(cache.blobs.isSound(file))
  }

  @Test
  fun `one that cannot be read is downloaded again`() {
    val file = cache.blobs.get(digest) { it.write(jar) }
    assumeTrue(file.toFile().setReadable(false) && !Files.isReadable(file))
    assertNull(cache.blobs.find(digest))
    cache.blobs.get(digest) { it.write(jar) }
    assertEquals("a jar", Files.readString(file))
  }

  @Test
  fun `what nobody remembers goes after a month`() {
    cache.tidy() // There is no directory yet.
    fun add(text: String, days: Long): Pair<String, Path> {
      val digest = Blob.of(text.toByteArray()).sha256
      val file = cache.blobs.get(digest) { it.write(text.toByteArray()) }
      Files.setLastModifiedTime(file, FileTime.from(Instant.now().minus(Duration.ofDays(days))))
      return digest to file
    }
    val (known, remembered) = add("in use", days = 100)
    val (_, recent) = add("from last week", days = 7)
    val (_, old) = add("from an old version", days = 31)
    val unfinished = directory.resolve("blobs/unfinished1.tmp")
    Files.copy(old, unfinished, StandardCopyOption.COPY_ATTRIBUTES)
    cache.resolvedPlugins.remember("a", listOf(ResolvedPlugin("A.jar", "sha256:$known")))

    cache.tidy()

    val left = listOf(remembered, recent).map { "blobs/${it.fileName}" } + "plugins.json"
    assertEquals(left.toSet(), files().toSet())
  }

  @Test
  fun `a digest is never a path`() {
    for (name in listOf("../a", "", digest.uppercase(), digest.drop(1))) {
      assertThrows(IllegalArgumentException::class.java) { cache.blobs.find(name) }
    }
  }

  // ── Hints ───────────────────────────────────────────────────────────

  @Test
  fun `the next session knows the snapshots of this one`() {
    assertNull(cache.snapshotIds.find("a"))
    cache.snapshotIds.remember("a", "snp_1")
    cache.snapshotIds.remember("b", "snp_2")
    cache.snapshotIds.remember("a", "snp_3")
    val next = DevCache(directory).snapshotIds
    assertEquals(listOf("snp_3", "snp_2", null), listOf("a", "b", "c").map(next::find))
    assertEquals(listOf("snapshots.json"), files())
  }

  @Test
  fun `one that trusts no earlier session knows its own alone, and leaves them to the next`() {
    cache.snapshotIds.remember("a", "snp_1")
    cache.snapshotIds.remember("b", "snp_2")
    val fresh = cache.withoutSnapshots()
    assertNull(fresh.snapshotIds.find("a"))
    fresh.snapshotIds.remember("a", "snp_3")
    assertEquals("snp_3", fresh.snapshotIds.find("a"))
    val next = DevCache(directory).snapshotIds
    assertEquals(listOf("snp_3", "snp_2"), listOf("a", "b").map(next::find))
    assertEquals(cache.blobs.get(digest) { it.write(jar) }, fresh.blobs.find(digest))
  }

  @Test
  fun `what is asked for now and then stays, and the oldest goes`() {
    for (i in 0..64) cache.snapshotIds.remember("$i", "snp_$i")
    assertNull(cache.snapshotIds.find("0"))
    assertEquals("snp_1", cache.snapshotIds.find("1"))
    cache.snapshotIds.remember("1", "snp_new")
    cache.snapshotIds.remember("65", "snp_65")
    assertNull(cache.snapshotIds.find("2"))
    assertEquals("snp_new", cache.snapshotIds.find("1"))
  }

  @Test
  fun `a file that cannot be read knows nothing, until it is written again`() {
    Files.createDirectories(directory)
    for (broken in
        listOf("", "{\"a\": \"snp", "[]", "{\"a\": {}}", "{\"a\": null}", "{\"a\": \"\"}")) {
      Files.writeString(directory.resolve("snapshots.json"), broken)
      assertNull(cache.snapshotIds.find("a"), broken)
      cache.snapshotIds.remember("a", "snp_1")
      assertEquals("snp_1", cache.snapshotIds.find("a"), broken)
    }
  }

  @Test
  fun `a directory that cannot be written is no fault of the session's`() {
    Files.writeString(directory, "a file in its place")
    cache.snapshotIds.remember("a", "snp_1")
    assertNull(cache.snapshotIds.find("a"))
  }

  @Test
  fun `the jars of a request are known in its order`() {
    val plugins =
        listOf(
            ResolvedPlugin("A b.jar", "sha256:$digest"),
            ResolvedPlugin("C.jar", "sha256:${"0".repeat(64)}"),
        )
    cache.resolvedPlugins.remember("a", plugins)
    assertEquals(plugins, cache.resolvedPlugins.find("a"))
    assertNull(cache.resolvedPlugins.find("b"))
  }

  @Test
  fun `and an entry that names anything but a jar is none`() {
    Files.createDirectories(directory)
    for (entry in listOf("$digest ../a.jar", "../../a a.jar", "a.jar", digest)) {
      Files.writeString(directory.resolve("plugins.json"), "{\"a\": \"$entry\"}")
      assertNull(cache.resolvedPlugins.find("a"), entry)
    }
  }

  private companion object {
    const val WRITERS = 20
  }
}
