package dev.propelmc.cli.session

import dev.propelmc.cli.config.DevWorld
import dev.propelmc.cli.config.ModeSelection
import dev.propelmc.cli.config.PropelToml
import dev.propelmc.cli.config.ReloadMode
import dev.propelmc.cli.config.ServerSource
import dev.propelmc.cli.config.ServerSpec
import dev.propelmc.cli.propel.Instance
import dev.propelmc.cli.propel.PropelUnreachableException
import dev.propelmc.cli.propel.Snapshot
import dev.propelmc.cli.server.BaseSnapshot
import dev.propelmc.cli.testing.shopMetadata
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class EarlyStartTest {

  @TempDir lateinit var project: Path
  private val found = EarlyStart.Found("digest", BaseSnapshot(Snapshot("snp_1"), devWorld = null))
  private val plan by lazy {
    Plan(
        shopMetadata(),
        ModeSelection(ReloadMode.DYNAMIC, null, instant = true),
        PropelToml(ServerSpec("paper", ServerSource.Managed("26.3"), eula = true)),
        DevState(project, ReloadMode.DYNAMIC, DevWorld("world", null, emptyMap()), "Shop"),
    )
  }

  private fun early(look: () -> EarlyStart.Found?, spawn: (EarlyStart.Found) -> Instance) =
      EarlyStart(plan, look, spawn).begin()

  @Test
  fun `its snapshot is known before its server is there`() {
    val restored = CountDownLatch(1)
    val early =
        early({ found }) {
          restored.await()
          Instance("ins_1", snapshot = it.base.snapshot.id)
        }
    assertEquals("snp_1", early.found()!!.base.snapshot.id)
    restored.countDown()
    assertEquals("ins_1", early.server()!!.id)
    assertTrue(early.cancel(), "the server is still to be ended")
  }

  @Test
  fun `without a snapshot, or the luck to find out, there is no server`() {
    val looks = listOf({ null }, { throw PropelUnreachableException("it sleeps") })
    for (look in looks) {
      val early = early(look) { error("there is nothing to start from") }
      assertNull(early.found())
      assertNull(early.server())
      assertFalse(early.cancel())
    }
  }

  @Test
  fun `a start that fails may have left a server behind`() {
    val early = early({ found }) { throw PropelUnreachableException("gone") }
    assertEquals("digest", early.found()!!.digest)
    assertNull(early.server())
    assertTrue(early.cancel())
  }

  @Test
  fun `an error ends it as quietly as anything else`() {
    val printed = ByteArrayOutputStream()
    val stderr = System.err
    System.setErr(PrintStream(printed))
    try {
      val early = early({ throw OutOfMemoryError("a jar of nothing but jars") }) { error("no") }
      assertNull(early.found())
      assertFalse(early.cancel())
    } finally {
      System.setErr(stderr)
    }
    assertEquals("", printed.toString())
  }

  @Test
  fun `one that is cancelled breaks off what it waits for`() {
    val spawning = CountDownLatch(1)
    val early =
        early({ found }) {
          spawning.countDown()
          CountDownLatch(1).await()
          error("nobody opens it")
        }
    spawning.await()
    assertTrue(early.cancel())
    assertNull(early.server())
  }

  @Test
  fun `once it is cancelled nothing starts, also after a look that is deaf to it`() {
    val looking = CountDownLatch(1)
    val done = AtomicBoolean()
    val started = AtomicBoolean()
    val early =
        early({
          looking.countDown()
          while (!done.get()) Thread.onSpinWait()
          found
        }) {
          started.set(true)
          Instance("ins_1")
        }
    looking.await()
    val cancelled = CompletableFuture<Boolean>()
    val canceller = Thread { cancelled.complete(early.cancel()) }.apply { start() }
    while (canceller.state != Thread.State.TIMED_WAITING) Thread.onSpinWait()
    assertFalse(cancelled.isDone, "it waits for the end of the look")
    done.set(true)
    assertFalse(cancelled.get())
    assertFalse(early.cancel(), "nor the second time")
    assertFalse(started.get())
  }

  @Test
  fun `it is wanted unless somebody says no`() {
    assertTrue(EarlyStart.isWanted({ null }))
    assertTrue(EarlyStart.isWanted(mapOf("PROPEL_DEV_PARALLEL_START" to "1")::get))
    assertFalse(EarlyStart.isWanted(mapOf("PROPEL_DEV_PARALLEL_START" to "0")::get))
  }
}
