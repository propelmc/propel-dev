package dev.propelmc.cli.ipc

import dev.propelmc.cli.testing.FakeCompanionSocket
import java.io.IOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/**
 * How [CompanionClient] pushes and pulls files, against a scripted companion. What the real one
 * makes of it is in the companion's own `StateTransferLoopbackTest`.
 */
class FileTransferTest {

  private val companion = FakeCompanionSocket()
  private val alive = AtomicBoolean(true)
  private val client = CompanionClient({ companion.endpoint }, isAlive = alive::get)
  private val push = PushFilesRequest("p", "dev", "Shop")
  private val pull = PullDeltaRequest("d", "dev", "Shop", emptyMap())

  @BeforeEach
  fun setUp() {
    companion.start()
    assertSame(CompanionClient.ConnectOutcome.Connected, client.connect(5_000))
    companion.awaitConnection()
  }

  @AfterEach
  fun tearDown() {
    client.close()
    companion.close()
  }

  private fun <T> async(work: () -> T): CompletableFuture<T> = CompletableFuture.supplyAsync(work)

  private fun <T> CompletableFuture<T>.soon(): T = get(5, TimeUnit.SECONDS)

  private fun pullText(timeoutMs: Long = 5_000) = async {
    client.pullDelta(pull, timeoutMs) { _, input -> input.readBytes().decodeToString() }
  }

  private fun delta(id: String = "d") =
      companion.send("""{"type":"filesDelta","requestId":"$id","status":"ok"}""")

  private fun chunk(text: String, last: Boolean, id: String = "d") =
      companion.send(
          """{"type":"chunk","requestId":"$id","payload":${text.length},"last":$last}""",
          text.toByteArray(),
      )

  // ── Push ────────────────────────────────────────────────────────────

  @Test
  fun `a push is announced, sent and confirmed`() {
    val result = async { client.pushFiles(push, 5_000) { it.write("files".toByteArray()) } }
    companion.awaitReceived(3) // The hello, the request and one chunk.
    companion.send("""{"type":"filesPushed","requestId":"earlier","status":"failed"}""")
    companion.send("""{"type":"filesPushed","requestId":"p","status":"ok","files":1}""")

    assertEquals(
        TransferResult.Ok(FilesPushed("p", TransferStatus.OK, files = 1)),
        result.soon(),
    )
    assertEquals(CompanionWire.encodePushFiles(push), companion.received[1])
    assertEquals("files", companion.payloads.single().decodeToString())
  }

  @Test
  fun `a refused push says why`() {
    for ((answer, expected) in
        listOf(
            """"status":"failed","message":"no room"""" to "no room",
            """"status":"failed"""" to "the server could not take the files",
            """"status":"unheard of"""" to "the server could not take the files",
        )) {
      val result = async { client.pushFiles(push, 5_000) {} }
      companion.send("""{"type":"filesPushed","requestId":"p",$answer}""")

      assertEquals(TransferResult.Failed(expected), result.soon())
    }
  }

  @Test
  fun `a push without an answer ends in time`() {
    assertSame(TransferResult.TimedOut, client.pushFiles(push, 150) {})

    alive.set(false)
    assertSame(TransferResult.ServerExited, client.pushFiles(push, 5_000) {})
  }

  @Test
  fun `a file that cannot be read breaks the push off and passes the reason on`() {
    val e =
        assertThrows(IOException::class.java) {
          client.pushFiles(push, 5_000) { throw IOException("the disk is gone") }
        }

    assertEquals("the disk is gone", e.message)
    companion.awaitReceived(3)
    assertEquals(Chunks.encode("p", 0, abort = true), companion.received.last())
    assertTrue(client.isConnected, "the next push may go better")
  }

  @Test
  fun `a connection that drops while files are sent ends the push`() {
    val result =
        client.pushFiles(push, 5_000) { out ->
          companion.dropConnection()
          val block = ByteArray(Chunks.SIZE)
          repeat(1_000) { out.write(block) }
        }

    assertSame(TransferResult.ServerExited, result)
    assertSame(TransferResult.ServerExited, client.pushFiles(push, 5_000) {})
  }

  // ── Pull ────────────────────────────────────────────────────────────

  @Test
  fun `a pull receives the bundle and the events in between`() {
    val result = pullText()
    companion.awaitReceived(2)
    delta()
    chunk("first ", last = false)
    companion.sendReady()
    chunk("second", last = true)

    assertEquals(TransferResult.Ok("first second"), result.soon())
    assertEquals(CompanionWire.encodePullDelta(pull), companion.received[1])
    assertTrue(client.serverReady)
  }

  @Test
  fun `a refused pull says why`() {
    for ((answer, expected) in
        listOf(
            """"status":"failed","message":"no"""" to "no",
            """"status":"failed"""" to "the server could not send its files",
        )) {
      val sent = companion.received.size
      val result = pullText()
      companion.awaitReceived(sent + 1)
      companion.send("""{"type":"filesDelta","requestId":"d",$answer}""")

      assertEquals(TransferResult.Failed(expected), result.soon())
    }
  }

  @Test
  fun `a delta that cannot be applied fails this pull and not the next`() {
    for (reason in listOf("the disk is full", null)) {
      val sent = companion.received.size
      val result = async {
        client.pullDelta(pull, 5_000) { _, input ->
          input.read()
          throw if (reason != null) IOException(reason) else IOException()
        }
      }
      companion.awaitReceived(sent + 1)
      delta()
      chunk("first", last = false)
      chunk("second", last = true)

      assertEquals(TransferResult.Failed(reason ?: "IOException"), result.soon())
    }
    companion.sendSaveComplete()
    assertTrue(client.awaitSaveComplete(5_000), "everything up to the last chunk was read")
  }

  @Test
  fun `a pull that was given up is never applied`() {
    assertSame(TransferResult.TimedOut, pullText(timeoutMs = 100).soon())
    delta()
    chunk("too late", last = true)

    companion.sendSaveComplete()
    assertTrue(client.awaitSaveComplete(5_000))
  }

  @Test
  fun `another pull's delta is none of this one's`() {
    val result = pullText()
    companion.awaitReceived(2)
    delta("earlier")
    chunk("not this", last = true, id = "earlier")
    companion.send("""{"type":"filesDelta","requestId":"earlier","status":"failed"}""")
    delta()
    chunk("this", last = true)

    assertEquals(TransferResult.Ok("this"), result.soon())
  }

  @Test
  fun `a slow bundle is waited for once it has begun`() {
    val result = pullText(timeoutMs = 300)
    companion.awaitReceived(2)
    delta()
    chunk("a", last = false)
    Thread.sleep(500)
    chunk("b", last = true)

    assertEquals(TransferResult.Ok("ab"), result.soon())
  }

  @Test
  fun `a server that goes ends the pull`() {
    val waiting = pullText()
    companion.awaitReceived(2)
    delta()
    chunk("half", last = false)
    companion.dropConnection()

    assertSame(TransferResult.ServerExited, waiting.soon())
    assertSame(TransferResult.ServerExited, pullText().soon())
  }

  @Test
  fun `a server that dies without a word ends the pull`() {
    alive.set(false)

    assertSame(TransferResult.ServerExited, pullText().soon())
  }

  // ── Deploys ─────────────────────────────────────────────────────────

  @Test
  fun `tells the companion how the deploy ended`() {
    assertTrue(client.sendDeployComplete())
    assertTrue(client.sendDeployFailed())

    companion.awaitReceived(3)
    assertEquals(
        listOf(CompanionWire.encodeDeployComplete(), CompanionWire.encodeDeployFailed()),
        companion.received.drop(1),
    )
  }
}
