package dev.propelmc.cli.watch

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import java.time.Instant
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/** Runs the real poll loop: [FileWatcher.start] has read the files when it returns. */
class FileWatcherTest {

  @TempDir lateinit var dir: File

  private val reports = LinkedBlockingQueue<List<String>>()
  private var watcher: FileWatcher? = null

  /** What joins the watch later than its other roots. */
  @Volatile private var late = emptyList<WatchRoot>()

  @AfterEach
  fun stop() {
    watcher?.stop()
  }

  private fun file(path: String) = File(dir, path)

  private fun write(path: String, text: String): File =
      file(path).apply {
        parentFile.mkdirs()
        writeText(text)
      }

  private fun watch(
      roots: () -> List<File> = { listOf(file("src")) },
      debounceMs: Long = 200,
      onChange: (List<String>) -> Unit = {},
  ) {
    watcher =
        FileWatcher({ roots().map(::WatchRoot) + late }, debounceMs) {
              reports += it
              onChange(it)
            }
            .also { it.start() }
  }

  /** The next report, as paths in the project. */
  private fun nextReport(): Set<String> {
    val report = checkNotNull(reports.poll(5, TimeUnit.SECONDS)) { "no change was reported" }
    val root = FileWatcher.normalizePath(dir.absolutePath)
    return report.map { it.removePrefix(root).drop(1).replace('\\', '/') }.toSet()
  }

  private fun paths(vararg paths: String) = paths.map(FileWatcher::normalizePath).toSet()

  @Test
  fun `a file is reported when it is created, changed and deleted`() {
    write("src/Existing.kt", "one")
    watch()

    write("src/New.kt", "new")
    assertEquals(paths("src/New.kt"), nextReport())

    write("src/Existing.kt", "one more")
    assertEquals(paths("src/Existing.kt"), nextReport())

    file("src/Existing.kt").delete()
    assertEquals(paths("src/Existing.kt"), nextReport())
  }

  @Test
  fun `a save that keeps the size is seen by its time`() {
    val file = write("src/A.kt", "one")
    watch()

    file.writeText("two")
    file.setLastModified(file.lastModified() + 5_000)

    assertEquals(paths("src/A.kt"), nextReport())
  }

  @Test
  fun `one that takes the place of another is seen, though its time and size are the same`() {
    val file = write("src/A.kt", "one")
    val other = write("other/A.kt", "two")
    val time = Instant.ofEpochSecond(1_800_000_000)
    for (each in listOf(file, other)) withTime(each.toPath(), time)
    val key = Files.readAttributes(file.toPath(), BasicFileAttributes::class.java).fileKey()
    assumeTrue(key != null, "this system does not tell files apart")
    watch()

    Files.move(other.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)

    assertEquals(FileTime.from(time), Files.getLastModifiedTime(file.toPath()))
    assertEquals(paths("src/A.kt"), nextReport())
  }

  @Test
  fun `everything in the sources is watched, but for what tools leave there`() {
    watch()

    for (path in listOf("src/.DS_Store", "src/.gradle/A.lock", "src/web/node_modules/a/index.js")) {
      write(path, "of some tool")
    }
    val sources = listOf("src/shop/build/Plot.kt", "src/build/B.kt", "src/lib.jar", "src/A.class")
    for (path in sources) write(path, "source")

    assertEquals(paths(*sources.toTypedArray()), nextReport())
  }

  @Test
  fun `a directory of libraries is watched for the jars in it alone`() {
    val known = System.currentTimeMillis()
    for (path in listOf("libs/api.jar", "libs/gone.jar")) write(path, "1").setLastModified(1)
    file("libs").setLastModified(1)
    watch()
    late = listOf(WatchRoot(file("libs"), known, onlyJars = true))
    Thread.sleep(300) // They were known, so that is no report.

    for (path in listOf("libs/notes.txt", "libs/old/api.jar")) write(path, "nothing to build with")
    write("libs/api.jar", "another")
    write("libs/New.JAR", "new")
    file("libs/gone.jar").delete()
    assertEquals(paths("libs/api.jar", "libs/New.JAR", "libs/gone.jar"), nextReport())
  }

  @Test
  fun `a root is watched whatever it is called`() {
    write("libs/Other.jar", "v1")
    watch({ listOf(file("libs/Other.jar"), file("build")) })

    write("libs/Other.jar", "version 2")
    assertEquals(paths("libs/Other.jar"), nextReport())

    write("build/generated/config.yml", "x")
    assertEquals(paths("build/generated/config.yml"), nextReport())
  }

  @Test
  fun `a root that appears later is a change`() {
    watch({ listOf(file("propel.toml")) })

    write("propel.toml", "[server]")

    assertEquals(paths("propel.toml"), nextReport())
  }

  @Test
  fun `the roots may change while it runs`() {
    write("config/a.yml", "a")
    var roots = listOf(file("src"))
    watch({ roots })

    roots = roots + file("config")
    assertEquals(paths("config/a.yml"), nextReport(), "a file new to the watch is a change")
    write("config/a.yml", "changed")
    assertEquals(paths("config/a.yml"), nextReport())
  }

  @Test
  fun `a root that is known until some time joins with what is newer than that`() {
    val known = System.currentTimeMillis()
    write("api/src/Old.kt", "old").setLastModified(known - 1)
    write("api/src/New.kt", "new").setLastModified(known)
    file("api/src").setLastModified(known - 1)
    watch()

    late = listOf(WatchRoot(file("api/src"), known))
    assertEquals(paths("api/src/New.kt"), nextReport())

    write("api/src/Old.kt", "changed").setLastModified(known - 1)
    assertEquals(paths("api/src/Old.kt"), nextReport(), "from then on it is a root like any other")
    write("api/src/Copied.kt", "with the time of its original").setLastModified(known - 1)
    assertEquals(paths("api/src/Copied.kt"), nextReport())
  }

  @Test
  fun `what was deleted before a root joined shows in the directory that it was in`() {
    val known = System.currentTimeMillis()
    for (path in listOf("api/src/kept/A.kt", "api/src/gone/B.kt", "api/src/.gradle/C.kt")) {
      write(path, "old").setLastModified(known - 1)
    }
    file("api/src/gone/B.kt").delete()
    for (path in listOf("api/src", "api/src/kept")) file(path).setLastModified(known - 1)
    file("api/src/gone").setLastModified(known)
    watch()

    late = listOf(WatchRoot(file("api/src"), known))
    assertEquals(paths("api/src/gone"), nextReport())

    // From then on a directory is no news, nor when the same root is known until another time.
    file("api/src/kept").setLastModified(known + 5_000)
    late = listOf(WatchRoot(file("api/src"), known + 1))
    write("api/src/gone/B.kt", "back")
    assertEquals(paths("api/src/gone/B.kt"), nextReport())
  }

  @Test
  fun `links are followed, but not in a circle`() {
    write("shared/A.kt", "a")
    write("src/B.kt", "b")
    val src = file("src").toPath()
    try {
      Files.createSymbolicLink(src.resolve("shared"), file("shared").toPath())
      Files.createSymbolicLink(src.resolve("itself"), src)
      Files.createSymbolicLink(src.resolve("nowhere"), file("nothing").toPath())
    } catch (e: IOException) {
      assumeTrue(false, "no links here: $e")
    }
    watch()
    write("shared/A.kt", "changed")
    assertEquals(paths("src/shared/A.kt"), nextReport())
  }

  @Test
  fun `a root that joins hides no change to a file that is watched already`() {
    val known = System.currentTimeMillis() + 60_000
    write("src/A.kt", "one")
    watch()

    write("src/A.kt", "one more")
    late = listOf(WatchRoot(file("src"), known), WatchRoot(file("src/A.kt"), known))

    assertEquals(paths("src/A.kt"), nextReport())
  }

  @Test
  fun `saves in quick succession are one report`() {
    watch(debounceMs = 1_000)

    write("src/A.kt", "a")
    Thread.sleep(300)
    write("src/B.kt", "b")

    assertEquals(paths("src/A.kt", "src/B.kt"), nextReport())
    assertNull(reports.poll(300, TimeUnit.MILLISECONDS))
  }

  @Test
  fun `a save during a rebuild starts the next one`() {
    var rebuilds = 0
    watch { if (rebuilds++ == 0) write("src/SavedMeanwhile.kt", "edit") }

    write("src/First.kt", "edit")

    assertEquals(paths("src/First.kt"), nextReport())
    assertEquals(paths("src/SavedMeanwhile.kt"), nextReport())
  }

  @Test
  fun `a look now reports what was saved before it, and waits for no more`() {
    watch(debounceMs = 60_000)
    val watcher = checkNotNull(watcher)
    watcher.lookNow()
    assertTrue(reports.isEmpty(), "nothing has changed")

    write("src/A.kt", "a")
    watcher.lookNow()
    assertEquals(paths("src/A.kt"), nextReport())

    write("src/B.kt", "b")
    Thread.sleep(300) // Its own looks have seen that one, and wait for more.
    assertTrue(reports.isEmpty())
    write("src/C.kt", "c")
    watcher.lookNow()
    assertEquals(paths("src/B.kt", "src/C.kt"), nextReport())
    watcher.lookNow()
    assertTrue(reports.isEmpty(), "each change is reported once")
  }

  /** Whoever asked would find a session that has yet to say that it is working. */
  @Test
  fun `a look does not end before another one has reported what it found`() {
    val (reporting, gate) = CountDownLatch(1) to CountDownLatch(1)
    watch(debounceMs = 60_000) {
      reporting.countDown()
      gate.await()
    }
    val watcher = checkNotNull(watcher)
    write("src/A.kt", "a")
    val first = CompletableFuture.runAsync(watcher::lookNow)
    assertTrue(reporting.await(5, TimeUnit.SECONDS))
    val second = CompletableFuture.runAsync(watcher::lookNow)
    Thread.sleep(200)
    assertFalse(second.isDone)
    gate.countDown()
    CompletableFuture.allOf(first, second).get(5, TimeUnit.SECONDS)
    assertEquals(1, reports.size)
  }

  @Test
  fun `two saves within a millisecond are two`() {
    val file = write("src/A.kt", "one").toPath()
    val time = Instant.ofEpochSecond(1_800_000_000, 1_000_000)
    Files.setLastModifiedTime(file, FileTime.from(time))
    assumeTrue(FileTime.from(time.plusNanos(100)) == withTime(file, time.plusNanos(100)))
    Files.setLastModifiedTime(file, FileTime.from(time))
    watch()

    Files.writeString(file, "two")
    withTime(file, time.plusNanos(100))

    assertEquals(paths("src/A.kt"), nextReport())
  }

  /** The time that [file] has then, which not every file system keeps as it was given. */
  private fun withTime(file: Path, time: Instant): FileTime =
      Files.getLastModifiedTime(Files.setLastModifiedTime(file, FileTime.from(time)))

  @Test
  fun `nothing is reported once it stopped`() {
    watch(debounceMs = 0)
    checkNotNull(watcher).stop()

    write("src/A.kt", "a")

    assertNull(reports.poll(500, TimeUnit.MILLISECONDS))
    assertTrue(reports.isEmpty())
  }

  @Test
  fun `it stops at once, not at its next look`() {
    watch()
    Thread.sleep(150) // Past its first look.
    val began = System.nanoTime()
    repeat(5) {
      checkNotNull(watcher).stop()
      watch()
    }
    assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - began) < 300)
  }
}
