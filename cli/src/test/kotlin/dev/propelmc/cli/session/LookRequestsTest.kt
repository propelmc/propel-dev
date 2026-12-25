package dev.propelmc.cli.session

import dev.propelmc.cli.session.LookRequests.Answer
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

internal class LookRequestsTest {

  /** A thread for each, or many would ask one after the other. */
  private val programs = Executors.newCachedThreadPool()

  @AfterEach fun endPrograms() = programs.shutdown()

  private fun asked(port: Int) =
      CompletableFuture.supplyAsync({ LookRequests.ask(port, 5_000) }, programs)

  private fun <T> CompletableFuture<T>.soon(): T = get(10, TimeUnit.SECONDS)

  @Test
  fun `whoever asks hears when it has looked, and not before`() {
    val gate = CountDownLatch(1)
    LookRequests { gate.await(5, TimeUnit.SECONDS) }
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
  fun `one look is for all who had asked when it began, and for nobody who asks later`() {
    val looks = LinkedBlockingQueue<CountDownLatch>()
    LookRequests {
          CountDownLatch(1).also(looks::add).await()
          true
        }
        .use { requests ->
          val answers = List(60) { asked(requests.port) }
          Thread.sleep(300)
          assertFalse(answers.any { it.isDone }, "it has not started yet")
          requests.start()
          val first = checkNotNull(looks.poll(5, TimeUnit.SECONDS))
          val late = asked(requests.port)
          Thread.sleep(100)
          first.countDown()
          answers.forEach { assertEquals(Answer.LOOKED, it.soon()) }

          val second = checkNotNull(looks.poll(5, TimeUnit.SECONDS))
          Thread.sleep(100)
          assertFalse(late.isDone)
          second.countDown()
          assertEquals(Answer.LOOKED, late.soon())
          assertTrue(looks.isEmpty())
        }
  }

  @Test
  fun `where the look comes to nothing, it hangs up`() {
    LookRequests { false }
        .use { requests ->
          requests.start()
          assertEquals(Answer.NOBODY, LookRequests.ask(requests.port, 5_000))
        }
  }

  @Test
  fun `one that hangs up without an answer is in nobody's way`() {
    LookRequests { true }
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
    val gone = LookRequests { true }.also { it.start() }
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
