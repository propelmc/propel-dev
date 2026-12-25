package dev.propelmc.cli.session

import dev.propelmc.cli.session.LookRequests.Answer
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test

internal class LookRequestsTest {

  private fun asked(port: Int) = CompletableFuture.supplyAsync { LookRequests.ask(port, 5_000) }

  private fun <T> CompletableFuture<T>.soon(): T = get(10, TimeUnit.SECONDS)

  @Test
  fun `whoever asks hears when it has looked, and not before`() {
    val gate = CountDownLatch(1)
    LookRequests { gate.await() }
        .use { requests ->
          requests.start()
          val answer = asked(requests.port)
          Thread.sleep(100)
          assertFalse(answer.isDone)
          gate.countDown()
          assertEquals(Answer.LOOKED, answer.soon())
        }
  }

  @Test
  fun `each of several that ask at once gets a look of its own`() {
    val looks = AtomicInteger()
    LookRequests { looks.incrementAndGet() }
        .use { requests ->
          val answers = List(5) { asked(requests.port) }
          Thread.sleep(100)
          assertFalse(answers.any { it.isDone }, "it has not started yet")
          requests.start()
          answers.forEach { assertEquals(Answer.LOOKED, it.soon()) }
          assertEquals(5, looks.get())
        }
  }

  @Test
  fun `one that hangs up without an answer is in nobody's way`() {
    LookRequests {}
        .use { requests ->
          requests.start()
          repeat(3) {
            val socket = Socket()
            socket.setSoLinger(true, 0) // The other side cannot write to it any more.
            socket.connect(InetSocketAddress(InetAddress.getLoopbackAddress(), requests.port))
            socket.close()
          }
          assertEquals(Answer.LOOKED, LookRequests.ask(requests.port, 5_000))
        }
  }

  @Test
  fun `a session that is gone is nobody, and one that is suspended is silent`() {
    val gone = LookRequests {}.also { it.start() }
    gone.close()
    assertEquals(Answer.NOBODY, LookRequests.ask(gone.port, 5_000))
    // The system still takes connections for a program that does nothing.
    ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { suspended ->
      assertEquals(Answer.SILENCE, LookRequests.ask(suspended.localPort, 100))
    }
  }

  @Test
  fun `one that hangs up on whoever asked has not looked`() {
    ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { other ->
      other.soTimeout = 5_000
      val answer = asked(other.localPort)
      other.accept().close()
      assertEquals(Answer.NOBODY, answer.soon())
    }
  }
}
