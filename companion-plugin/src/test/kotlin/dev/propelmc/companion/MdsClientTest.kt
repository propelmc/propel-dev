package dev.propelmc.companion

import dev.propelmc.companion.testing.FakeMetadataService
import java.net.ServerSocket
import java.util.logging.Logger
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

class MdsClientTest {

  private val service = FakeMetadataService()
  private val changes = mutableListOf<MdsClient.Metadata>()

  private fun client(url: String = service.url, timeoutMs: Int = 2_000) =
      MdsClient(Logger.getLogger("mds"), changes::add, url, timeoutMs)

  @AfterEach fun tearDown() = service.close()

  @Test
  fun `reads the token, the world and the pending deploy`() {
    service.publish(version = 1, token = "t0k3n", pending = true)

    val metadata = client().refresh()

    assertEquals(1, metadata.version)
    assertEquals("t0k3n", metadata.devToken)
    assertEquals("world", metadata.devWorld)
    assertTrue(metadata.deployPending)
  }

  @Test
  fun `before Propel delivers anything there is no token`() {
    val metadata = client().refresh() // As captured: `{}` and version 0.

    assertEquals(0, metadata.version)
    assertNull(metadata.devToken)
    assertNull(metadata.devWorld)
    assertFalse(metadata.deployPending)
    assertTrue(changes.isEmpty())
  }

  @Test
  fun `hears of each version once`() {
    val client = client()
    service.publish(version = 1, token = "first")
    client.refresh()
    client.refresh()
    service.publish(version = 2, token = "second")
    client.refresh()

    assertEquals(listOf("first", "second"), changes.map { it.devToken })
    assertEquals("second", client.current.devToken)
  }

  @Test
  fun `an older version changes nothing`() {
    val client = client()
    service.publish(version = 5, token = "new")
    client.refresh()
    service.publish(version = 4, token = "old")

    assertEquals("new", client.refresh().devToken)
  }

  @Test
  fun `keeps what it knows when the service does not answer`() {
    val client = client(timeoutMs = 1_000)
    service.publish(version = 1)
    client.refresh()

    service.delayMs = 1_500
    assertEquals("secret", client.refresh().devToken)
    service.delayMs = 0
    service.status = 503
    service.version = "9"
    assertEquals(1, client.refresh().version)
    service.close()
    assertEquals("secret", client.refresh().devToken)
  }

  @Test
  fun `a host without the service has no token`() {
    val port = ServerSocket(0).use { it.localPort }

    assertNull(client("http://127.0.0.1:$port").refresh().devToken)
  }

  @Test
  fun `an answer without a version is not Propel's`() {
    service.publish(version = 1)
    service.version = null
    assertEquals(0, client().refresh().version)
    service.version = "soon"
    assertEquals(0, client().refresh().version)
  }

  @ParameterizedTest
  @ValueSource(
      strings = ["[]", "\"text\"", "null", "", """{"dev_token":{"a":1},"dev_world":" "}"""]
  )
  fun `other metadata has none of the session's`(body: String) {
    service.body = body
    service.version = "3"

    val metadata = client().refresh()

    assertEquals(3, metadata.version)
    assertNull(metadata.devToken)
    assertNull(metadata.devWorld)
    assertFalse(metadata.deployPending)
  }

  @Test
  fun `metadata that isn't JSON is ignored`() {
    service.body = "{not json"
    service.version = "3"

    assertEquals(0, client().refresh().version)
  }

  @Test
  fun `never prints the token`() {
    service.publish(version = 1, token = "t0k3n")

    val printed = client().refresh().toString()

    assertFalse("t0k3n" in printed, printed)
  }
}
