package dev.propelmc.cli.ipc

import dev.propelmc.cli.testing.FakeCompanionSocket
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.InvalidPathException
import java.util.concurrent.atomic.AtomicReference
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Edge-case tests for [CompanionClient]'s `pushFiles` and `pullDelta` transfers. */
class CompanionClientTransferTest {

  private fun connectOrFail(client: CompanionClient) {
    assertEquals(CompanionClient.ConnectOutcome.Connected, client.connect(5_000))
  }

  @Test
  fun `a non-IOException while applying a pull fails only that pull and keeps the connection`() {
    FakeCompanionSocket().use { companion ->
      companion.start()
      CompanionClient({ companion.endpoint }).use { client ->
        connectOrFail(client)
        companion.awaitConnection()
        val sender = Thread {
          companion.awaitReceived(2) // hello + pullDelta
          companion.send(
              """{"type":"filesDelta","requestId":"p1","status":"ok","changed":0,"deleted":0}"""
          )
          companion.send("""{"type":"chunk","requestId":"p1","last":true}""")
        }
        sender.start()

        val result =
            client.pullDelta(PullDeltaRequest("p1", "dev", "Shop", emptyMap()), 5_000) { _, _ ->
              throw InvalidPathException("a?b.txt", "illegal char")
            }
        sender.join(2_000)

        val failed = assertInstanceOf(TransferResult.Failed::class.java, result)
        assertTrue(failed.message.contains("illegal char"), failed.message)
        assertTrue(client.isConnected, "non-IOException in pull must not kill the connection")
      }
    }
  }

  @Test
  fun `a stuck push times out and close does not deadlock on a blocked write`() {
    val (server1, _) = startSilentPeer()
    server1.use {
      val ep = CompanionEndpoint("127.0.0.1", server1.localPort, "test-token")
      CompanionClient({ ep }).use { client ->
        connectOrFail(client)
        val start = System.currentTimeMillis()
        val result =
            client.pushFiles(PushFilesRequest("u1", "dev", "Shop"), timeoutMs = 400) { out ->
              val block = ByteArray(BLOCK_SIZE) { 1 }
              repeat(BLOCK_COUNT) { out.write(block) }
            }
        val elapsed = System.currentTimeMillis() - start
        assertEquals(TransferResult.TimedOut, result)
        assertTrue(elapsed < 4_000, "stuck push took ${elapsed}ms instead of timing out near 400ms")
      }
    }

    val (server2, _) = startSilentPeer()
    server2.use {
      val ep = CompanionEndpoint("127.0.0.1", server2.localPort, "test-token")
      val client = CompanionClient({ ep })
      connectOrFail(client)
      val pushResult = AtomicReference<TransferResult<FilesPushed>>()
      val pusher = Thread {
        pushResult.set(
            client.pushFiles(PushFilesRequest("u2", "dev", "Shop"), timeoutMs = 30_000) { out ->
              val block = ByteArray(BLOCK_SIZE) { 2 }
              repeat(BLOCK_COUNT) { out.write(block) }
            }
        )
      }
      pusher.start()
      Thread.sleep(200)
      val closeStart = System.currentTimeMillis()
      client.close()
      val closeElapsed = System.currentTimeMillis() - closeStart
      pusher.join(2_000)
      assertTrue(closeElapsed < 2_000, "close() deadlocked for ${closeElapsed}ms")
      assertEquals(TransferResult.ServerExited, pushResult.get())
    }
  }

  /** Accepts, completes the welcome handshake, and then never reads again so writes block. */
  private fun startSilentPeer(): Pair<ServerSocket, Thread> {
    val server = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
    val thread = Thread {
      try {
        val sock = server.accept()
        val reader = sock.getInputStream().bufferedReader()
        reader.readLine()
        val welcome =
            """{"type":"welcome","protocolVersion":${CompanionWire.PROTOCOL_VERSION},""" +
                """"serverReady":true,"capability":"none"}"""
        sock.getOutputStream().write("$welcome\n".toByteArray())
        sock.getOutputStream().flush()
        Thread.sleep(10_000)
        sock.close()
      } catch (_: Exception) {}
    }
    thread.isDaemon = true
    thread.start()
    return server to thread
  }

  private companion object {
    const val BLOCK_SIZE = 64 * 1024
    const val BLOCK_COUNT = 1024
  }
}
