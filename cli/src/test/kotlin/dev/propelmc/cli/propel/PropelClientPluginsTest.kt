package dev.propelmc.cli.propel

import com.google.gson.JsonParser
import dev.propelmc.cli.config.PluginSource
import dev.propelmc.cli.testing.FakePropelDaemon
import dev.propelmc.cli.testing.FakePropelDaemon.Companion.fixture
import dev.propelmc.cli.testing.FakePropelDaemon.Companion.head
import dev.propelmc.cli.testing.FakePropelDaemon.Companion.json
import dev.propelmc.cli.testing.FakePropelDaemon.Companion.raw
import dev.propelmc.cli.testing.FakePropelDaemon.Reply
import dev.propelmc.cli.testing.FakePropelDaemon.Request
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** What [PropelClient] does for whoever has to look into the jars of published plugins. */
abstract class PropelClientPluginsContract : PropelClientTestBase() {

  @Test
  fun `downloads a blob as it is`() {
    val jar = ByteArray(200_000) { (it * 31).toByte() }
    val answer = { _: Request -> raw(jar, 200, "content-type: application/octet-stream") }
    withClient(answer) { client, daemon ->
      val out = ByteArrayOutputStream()
      client.downloadBlob("ab", out)

      assertArrayEquals(jar, out.toByteArray())
      assertEquals("GET /v1/blobs/sha256:ab", "${daemon.requests.single()}")
      assertEquals("application/octet-stream", daemon.requests.single().headers["accept"])
    }
  }

  @Test
  fun `a blob that is not there is not found`() {
    withClient({ json(fixture("error-no-blob.json"), status = 404) }) { client, _ ->
      val e =
          assertThrows(PropelApiException::class.java) {
            client.downloadBlob("00", ByteArrayOutputStream())
          }
      assertEquals(PropelApiException.NOT_FOUND, e.code)
      assertTrue(e.isAboutPlugins)
    }
  }

  @Test
  fun `a blob that is cut off is Propel's fault, and one that does not fit is not`() {
    val cut = Reply { it.write((head(200, "content-length: 1000") + "half").toByteArray()) }
    withClient({ cut }) { client, _ ->
      assertThrows(PropelUnreachableException::class.java) {
        client.downloadBlob("ab", ByteArrayOutputStream())
      }
    }
    val full =
        object : OutputStream() {
          override fun write(b: Int) = throw IOException("the disk is full")
        }
    withClient({ raw(ByteArray(10)) }) { client, _ ->
      val e = assertThrows(IOException::class.java) { client.downloadBlob("ab", full) }
      assertEquals("the disk is full", e.message)
      assertFalse(e is PropelException)
    }
  }

  private val luckperms = PluginSource.Modrinth("luckperms", "5.5.71")
  private val via = PluginSource.Url("https://cdn.example.org/ViaVersion-5.13.1.jar", "8c3d")

  @Test
  fun `has Propel find the jars of plugins`() {
    withClient({ json(fixture("plugins-resolved.json")) }) { client, daemon ->
      val request = ResolvePluginsRequest.of("paper@26.3", listOf(luckperms, via), "version = 1")
      val plugins = client.resolvePlugins(request)

      assertEquals(
          listOf("LuckPerms-Bukkit-5.5.71.jar", "ViaVersion-5.13.1.jar"),
          plugins.map { it.filename },
      )
      assertEquals(
          "49cecb66fa1fd22a133039a490e9c1e5095a238e7cd66eb9d2a16fe6c897550d",
          plugins.first().digest,
      )
      assertEquals(1_501_521, plugins.first().bytes)
      val sent = daemon.requests.single()
      assertEquals("POST /v1/plugins/resolve", "$sent")
      val expected =
          """{"server_type":"paper@26.3","plugins":["modrinth:luckperms@5.5.71",
             {"url":"${via.url}","sha256":"8c3d"}],"lock":"version = 1","offline":false}"""
      assertEquals(JsonParser.parseString(expected), JsonParser.parseString(sent.text))
    }
  }

  @Test
  fun `a request without a lock has none, and one can do without the network`() {
    withClient({ json("""{"plugins":[]}""") }) { client, daemon ->
      client.resolvePlugins(ResolvePluginsRequest("paper", emptyList(), offline = true))

      assertEquals(
          JsonParser.parseString("""{"server_type":"paper","plugins":[],"offline":true}"""),
          JsonParser.parseString(daemon.requests.single().text),
      )
    }
  }

  @Test
  fun `an answer that names no jar, or anything but one, is none`() {
    val digest = "a".repeat(64)
    val answers =
        listOf(
            """{"plugins":[]}""",
            """{"plugins":[{"filename":"../a.jar","sha256":"sha256:$digest"}]}""",
            """{"plugins":[{"filename":"a.txt","sha256":"sha256:$digest"}]}""",
            """{"plugins":[{"filename":".a.jar","sha256":"sha256:$digest"}]}""",
            """{"plugins":[{"filename":"a.jar","sha256":"sha256:../../a"}]}""",
        )
    for (answer in answers) {
      withClient({ json(answer) }) { client, _ ->
        assertThrows(PropelProtocolException::class.java) {
          client.resolvePlugins(ResolvePluginsRequest.of("paper", listOf(luckperms)))
        }
      }
    }
  }

  @Test
  fun `what is wrong with a plugin is told from what is wrong with Propel`() {
    val refusals =
        mapOf(
            "plugins-unknown-version.json" to 422,
            // How a Propel answers that does not know the call yet.
            "error-not-found-route.json" to 404,
            "error-method-not-allowed.json" to 405,
        )
    for ((answer, status) in refusals) {
      withClient({ json(fixture(answer), status) }) { client, _ ->
        val e =
            assertThrows(PropelApiException::class.java) {
              client.resolvePlugins(ResolvePluginsRequest.of("paper", listOf(luckperms)))
            }
        assertTrue(e.isAboutPlugins, answer)
      }
    }
    assertTrue(PropelApiException(503, "download_failed", "").isAboutPlugins)
    assertTrue(PropelApiException(405, PropelApiException.UNKNOWN, "").isAboutPlugins)
    for ((status, code) in listOf(401 to "unauthorized", 409 to "in_use", 500 to "internal")) {
      assertFalse(PropelApiException(status, code, "").isAboutPlugins, code)
    }
  }
}

class PropelClientPluginsOverTcpTest : PropelClientPluginsContract() {
  override fun daemon(answer: (Request) -> Reply) = FakePropelDaemon.tcp(answer)
}

class PropelClientPluginsOverUnixSocketTest : PropelClientPluginsContract() {
  override fun daemon(answer: (Request) -> Reply) = unixDaemon(answer)
}
