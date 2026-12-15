package dev.propelmc.cli.ipc

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Test

/** What depends on which thread comes first. The rest is in [FileTransferTest]. */
class PendingPullTest {

  private val applied = AtomicInteger()
  private val pending = PendingPull("d") { _, _ -> applied.incrementAndGet() }
  private val nothing = ChunkInputStream("d", { null }, {})

  @Test
  fun `a connection that drops after the delta was applied changes nothing`() {
    pending.receive(FilesDelta("d"), nothing)
    pending.connectionDropped()

    assertEquals(TransferResult.Ok(1), pending.await(0) { false })
  }

  @Test
  fun `a connection that drops first ends the wait`() {
    pending.connectionDropped()

    assertSame(TransferResult.ServerExited, pending.await(5_000) { true })
  }

  @Test
  fun `a delta that comes after the wait was given up is not applied`() {
    assertSame(TransferResult.TimedOut, pending.await(0) { true })

    pending.receive(FilesDelta("d"), nothing)

    assertEquals(0, applied.get())
  }

  @Test
  fun `neither the clock nor a dead server cuts short what is being applied`() {
    val started = CountDownLatch(1)
    val finish = CountDownLatch(1)
    val slow =
        PendingPull("d") { _, _ ->
          started.countDown()
          finish.await(5, TimeUnit.SECONDS)
          "applied"
        }
    val reader = thread {
      slow.receive(FilesDelta("d"), nothing)
      slow.finish()
    }
    started.await(5, TimeUnit.SECONDS)
    thread {
      Thread.sleep(200)
      finish.countDown()
    }

    assertEquals(TransferResult.Ok("applied"), slow.await(0) { false })
    reader.join()
  }
}
