package dev.propelmc.cli.propel

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.propelmc.cli.testing.FakePropelDaemon
import dev.propelmc.cli.testing.FakePropelDaemon.Companion.fixture
import dev.propelmc.cli.testing.FakePropelDaemon.Companion.head
import dev.propelmc.cli.testing.FakePropelDaemon.Companion.json
import dev.propelmc.cli.testing.FakePropelDaemon.Companion.ndjson
import dev.propelmc.cli.testing.FakePropelDaemon.Companion.raw
import dev.propelmc.cli.testing.FakePropelDaemon.Companion.recorded
import dev.propelmc.cli.testing.FakePropelDaemon.Reply
import dev.propelmc.cli.testing.FakePropelDaemon.Request
import java.io.IOException
import java.net.SocketTimeoutException
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

abstract class PropelClientContract : PropelClientTestBase() {

  // ── Health and what every call has in common ────────────────────────

  @Test
  fun `reads the real health answer`() {
    withClient({ json(fixture("health.json")) }) { client, daemon ->
      val health = client.health()

      assertEquals("ok", health.status)
      assertEquals("0.1.0", health.version)
      assertEquals("d1c40810cc31", health.buildId)
      assertEquals(1, health.api)
      assertEquals("firecracker", health.backend)
      assertEquals(1, health.instances)
      assertEquals(8, health.maxInstances)
      val request = daemon.requests.single()
      assertEquals("GET /v1/health", request.toString())
      assertEquals("Bearer secret", request.headers["authorization"])
      assertEquals("application/json", request.headers["accept"])
      assertTrue(request.headers.getValue("user-agent").startsWith("propel-dev/"))
    }
  }

  @Test
  fun `sends no Authorization without a token`() {
    withClient({ json(fixture("health.json")) }, token = null) { client, daemon ->
      client.health()

      assertNull(daemon.requests.single().headers["authorization"])
    }
  }

  @Test
  fun `decodes the real refusal of a missing token`() {
    withClient({ recorded("error-unauthorized.http") }) { client, _ ->
      val e = assertThrows(PropelApiException::class.java) { client.health() }

      assertEquals(401, e.status)
      assertEquals(PropelApiException.UNAUTHORIZED, e.code)
      assertTrue(e.message!!.contains("missing `Authorization: Bearer <token>`"))
      assertFalse(e.retryable)
    }
  }

  @Test
  fun `a console command is sent with what is expected of it`() {
    val answer = """{"matched":true,"lines":["a","b"],"offset_from":1,"offset_to":9}"""
    withClient({ json(answer) }) { client, daemon ->
      val result = client.exec("ins_1", ExecRequest("list", "b", timeoutMs = 500))

      assertEquals(ExecResult(matched = true, lines = listOf("a", "b"), offsetTo = 9), result)
      val request = daemon.requests.single()
      assertEquals("POST /v1/instances/ins_1/exec", request.toString())
      assertEquals(
          JsonParser.parseString("""{"line":"list","expect":"b","timeout_ms":500}"""),
          JsonParser.parseString(request.text),
      )
      client.exec("ins_1", ExecRequest("list", null, timeoutMs = 500))
      assertEquals("""{"line":"list","timeout_ms":500}""", daemon.requests.last().text)
    }
  }

  @Test
  fun `an answer without Propel's header is not Propel`() {
    val other = Reply {
      it.write((head(200, "content-length: 2", api = null) + "{}").toByteArray())
    }
    withClient({ other }) { client, daemon ->
      val e = assertThrows(PropelUnreachableException::class.java) { client.health() }

      assertEquals("${daemon.target} answers, but it is not a Propel daemon", e.message)
    }
  }

  @Test
  fun `another version of the API is refused by name`() {
    val newer = Reply { it.write((head(200, "content-length: 2", api = "2") + "{}").toByteArray()) }
    withClient({ newer }) { client, _ ->
      val e = assertThrows(PropelProtocolException::class.java) { client.health() }

      assertTrue(e.message!!.contains("speaks version 2 of its API, Propel Dev speaks 1"))
    }
  }

  @Test
  fun `an answer that isn't JSON is reported as such`() {
    withClient({ json("<html>") }) { client, _ ->
      assertThrows(PropelProtocolException::class.java) { client.health() }
    }
    withClient({ json("") }) { client, _ ->
      val e = assertThrows(PropelProtocolException::class.java) { client.health() }
      assertEquals("Propel's answer was empty", e.message)
    }
  }

  @Test
  fun `an error that isn't in Propel's shape still has its status`() {
    for (body in listOf("", "Bad Gateway", """{"error":"text"}""", "{}")) {
      withClient({ json(body, status = 502) }) { client, _ ->
        val e = assertThrows(PropelApiException::class.java) { client.health() }

        assertEquals(502, e.status)
        assertEquals(PropelApiException.UNKNOWN, e.code)
        assertEquals("Propel answered with an error (HTTP 502)", e.message)
        assertNull(e.details)
      }
    }
  }

  @Test
  fun `a daemon that never answers is given up on`() {
    val release = CountDownLatch(1)
    val silent = Reply { release.await(10, TimeUnit.SECONDS) }
    daemon { silent }
        .use { daemon ->
          PropelTransport.to(daemon.target).use { transport ->
            val request = TransportRequest("GET", "/", emptyMap(), null, 200, 200)

            assertThrows(SocketTimeoutException::class.java) { transport.send(request) }
            release.countDown()
          }
        }
  }

  @Test
  fun `a wait for the answer can be interrupted`() {
    val asked = CountDownLatch(1)
    val release = CountDownLatch(1)
    val silent = Reply {
      asked.countDown()
      release.await(10, TimeUnit.SECONDS)
    }
    withClient({ silent }) { client, _ ->
      val result = AtomicReference<Result<Health>>()
      val call = Thread { result.set(runCatching { client.health() }) }
      call.start()
      assertTrue(asked.await(5, TimeUnit.SECONDS))

      call.interrupt()
      call.join(5_000)
      release.countDown()

      assertInstanceOf(InterruptedException::class.java, result.get()?.exceptionOrNull())
    }
  }

  @Test
  fun `an answer that stops halfway is an error`() {
    val half = Reply { it.write((head(200, "content-length: 100") + "{").toByteArray()) }
    withClient({ half }) { client, _ ->
      assertThrows(PropelUnreachableException::class.java) { client.health() }
    }
  }

  @Test
  fun `a body that goes quiet is given up on`() {
    val release = CountDownLatch(1)
    val quiet = Reply {
      it.write((head(200, "content-length: 100") + "{").toByteArray())
      it.flush()
      release.await(10, TimeUnit.SECONDS)
    }
    val timeouts = PropelClient.Timeouts(callMs = 5_000, idleMs = 200)
    withClient({ quiet }, timeouts) { client, _ ->
      val e = assertThrows(PropelUnreachableException::class.java) { client.health() }

      assertTrue(e.message!!.contains("no data for 200 ms"), e.message)
      release.countDown()
    }
  }

  @Test
  fun `nothing listening is unreachable`() {
    val daemon = daemon { json("{}") }
    daemon.close()

    PropelClient(daemon.target, null).use { client ->
      val e = assertThrows(PropelUnreachableException::class.java) { client.health() }
      assertTrue(e.message!!.startsWith("No answer from Propel at ${daemon.target}"), e.message)
    }
  }

  // ── Blobs ───────────────────────────────────────────────────────────

  @Test
  fun `a blob Propel has is not sent again`() {
    val blob = Blob.of("hello".toByteArray())
    withClient({ recorded("blob-head-present.http") }) { client, daemon ->
      assertFalse(client.ensureBlob(blob))

      assertEquals(
          "HEAD /v1/blobs/sha256:2cf24dba5fb0a30e26e83b2ac5b9e29e1b161e5c1fa7425e73043362938b9824",
          daemon.requests.single().toString(),
      )
    }
  }

  @Test
  fun `a blob Propel does not have is uploaded with its digest`() {
    val file = Files.write(temp.resolve("big.bin"), ByteArray(300_000) { it.toByte() })
    val blob = Blob.of(file)
    val answer = { request: Request ->
      if (request.method == "HEAD") recorded("blob-head-absent.http")
      else json(fixture("blob-created.json"), status = 201)
    }
    withClient(answer) { client, daemon ->
      assertTrue(client.ensureBlob(blob))

      val upload = daemon.requests.last()
      assertEquals("POST /v1/blobs", upload.toString())
      assertEquals("sha256:${blob.sha256}", upload.headers["propel-sha256"])
      assertEquals("300000", upload.headers["content-length"])
      assertEquals("application/octet-stream", upload.headers["content-type"])
      assertArrayEquals(Files.readAllBytes(file), upload.body)
    }
  }

  @Test
  fun `reads the real answer to an upload`() {
    withClient({ json(fixture("blob-created.json"), status = 201) }) { client, _ ->
      val stored = client.uploadBlob("ab", RequestBody.of(ByteArray(0)))

      assertEquals(1918, stored.bytes)
      assertTrue(stored.sha256.startsWith("338aad60"))
    }
  }

  @Test
  fun `a digest that does not match is Propel's error`() {
    withClient({ json(fixture("error-blob-mismatch.json"), status = 400) }) { client, _ ->
      val e =
          assertThrows(PropelApiException::class.java) {
            client.uploadBlob("00", RequestBody.of(byteArrayOf(1)))
          }

      assertEquals("invalid_argument", e.code)
      assertTrue(e.message!!.contains("sha256 mismatch"))
    }
  }

  @Test
  fun `a refused HEAD has no body to explain it`() {
    withClient({ raw(ByteArray(0), status = 401) }) { client, _ ->
      val e = assertThrows(PropelApiException::class.java) { client.hasBlob("ab") }

      assertEquals(PropelApiException.UNAUTHORIZED, e.code)
    }
  }

  // ── Building ────────────────────────────────────────────────────────

  private val request =
      CreateSnapshotRequest(
          recipe = "schema = 1\n",
          lock = "version = 1\n",
          origin = "propel.toml",
          inputs =
              UploadedInputs(
                  plugins = mapOf(2 to listOf(UploadedFile("a.jar", "aa"))),
                  files = mapOf(0 to "ff"),
                  world = "ww",
              ),
      )

  @Test
  fun `follows the real stream of a build to its snapshot`() {
    val progress = mutableListOf<BuildProgress>()
    val answer = { _: Request ->
      ndjson { send -> fixture("build-fresh.ndjson").lines().forEach { send("$it\n") } }
    }
    withClient(answer) { client, daemon ->
      val snapshot = client.createSnapshot(request, progress::add)

      assertEquals("snp_01M9XHXYER1E07P6B7FTA5TMXT", snapshot.id)
      assertEquals("propel-dev-wt", snapshot.name)
      assertFalse(snapshot.cached)
      assertEquals("26.3", snapshot.lock?.getAsJsonObject("server")?.get("version")?.asString)
      assertEquals(BuildProgress("resolve", "resolving the recipe"), progress.first())
      // The keepalive that repeats a phase.
      assertTrue(BuildProgress("boot", null) in progress)
      assertEquals("commit", progress.last().phase)

      val sent = daemon.requests.single()
      assertEquals("application/x-ndjson", sent.headers["accept"])
      assertEquals("application/json", sent.headers["content-type"])
      assertEquals(
          JsonParser.parseString(
              """
              {"recipe": "schema = 1\n", "lock": "version = 1\n", "locked": false,
               "origin": "propel.toml",
               "inputs": {"plugins": {"2": [{"name": "a.jar", "sha256": "aa"}]}, "mods": {},
                          "files": {"0": "ff"}, "world": "ww"}}
              """
          ),
          JsonParser.parseString(sent.text),
      )
    }
  }

  @Test
  fun `a stream may break a line anywhere`() {
    val answer = { _: Request ->
      ndjson { send -> fixture("build-cached.ndjson").chunked(997).forEach(send) }
    }
    withClient(answer) { client, _ ->
      val snapshot = client.createSnapshot(request)

      assertEquals("snp_01M9XHMCMNTVDHGH2V25Q5H66B", snapshot.id)
      assertTrue(snapshot.cached)
    }
  }

  @Test
  fun `the error that ends a stream lists the recipe's problems`() {
    val answer = { _: Request -> ndjson { it(fixture("build-recipe-invalid.ndjson")) } }
    withClient(answer) { client, _ ->
      val e = assertThrows(PropelApiException::class.java) { client.createSnapshot(request) }

      assertNull(e.status)
      assertEquals("recipe_invalid", e.code)
      assertEquals(1, e.problems.size)
      assertTrue(e.problems.single().startsWith("server.eula: must be true"))
    }
  }

  @Test
  fun `a build refused before it starts is a plain error`() {
    withClient({ json(fixture("error-unknown-field.json"), status = 400) }) { client, _ ->
      val e = assertThrows(PropelApiException::class.java) { client.createSnapshot(request) }

      assertEquals(400, e.status)
      assertTrue(e.message!!.contains("unknown field `nmae`"))
      assertEquals(emptyList<String>(), e.problems)
    }
  }

  @Test
  fun `an unknown event is skipped, and a stream without a result is an error`() {
    val answer = { _: Request -> ndjson { it("{\"event\":\"new\"}\n\n{\"noEvent\":1}\n") } }
    withClient(answer) { client, _ ->
      val e = assertThrows(PropelProtocolException::class.java) { client.createSnapshot(request) }

      assertEquals("Propel ended the build without a result", e.message)
    }
  }

  @Test
  fun `interrupting a build hangs up, which is how Propel cancels it`() {
    val hungUp = CountDownLatch(1)
    val started = CountDownLatch(1)
    val answer = { _: Request ->
      ndjson { send ->
        try {
          while (true) {
            send("{\"event\":\"progress\",\"phase\":\"boot\"}\n")
            Thread.sleep(20)
          }
        } catch (e: IOException) {
          hungUp.countDown()
          throw e
        }
      }
    }
    withClient(answer) { client, _ ->
      val failure = AtomicReference<Throwable>()
      val build = Thread {
        try {
          client.createSnapshot(request) { started.countDown() }
        } catch (@Suppress("TooGenericExceptionCaught") e: Throwable) {
          failure.set(e)
        }
      }
      build.start()
      assertTrue(started.await(5, TimeUnit.SECONDS))

      build.interrupt()
      build.join(5_000)

      assertInstanceOf(InterruptedException::class.java, failure.get())
      assertTrue(hungUp.await(5, TimeUnit.SECONDS), "the daemon must see the client leave")
    }
  }

  // ── Instances ───────────────────────────────────────────────────────

  @Test
  fun `says whether a snapshot can still be used`() {
    withClient({ json(fixture("snapshot.json")) }) { client, daemon ->
      val snapshot = client.getSnapshot("snp_1")!!

      assertEquals("snp_01MA06E8BT073HBRKJCWC2CC8R", snapshot.id)
      assertTrue(snapshot.eligible)
      assertEquals("GET /v1/snapshots/snp_1", "${daemon.requests.single()}")
    }
    withClient({ json(fixture("snapshot-ineligible.json")) }) { client, _ ->
      assertFalse(client.getSnapshot("snp_1")!!.eligible)
    }
  }

  @Test
  fun `a snapshot that is gone is null, and any other refusal is an error`() {
    withClient({ json(fixture("error-not-found.json"), status = 404) }) { client, _ ->
      assertNull(client.getSnapshot("snp_x"))
    }
    withClient({ recorded("error-unauthorized.http") }) { client, _ ->
      assertThrows(PropelApiException::class.java) { client.getSnapshot("snp_x") }
    }
  }

  @Test
  fun `spawns a server with its metadata`() {
    withClient({ json(fixture("instance-spawned.json"), status = 201) }) { client, daemon ->
      val metadata = JsonObject().apply { addProperty("dev_token", "t0k3n") }

      val instance = client.spawnInstance(SpawnRequest("snp_1", name = "dev", metadata = metadata))

      assertEquals("ins_01M9XHVW95D80PRFRJATFSVMRP", instance.id)
      assertEquals("ready", instance.state)
      assertEquals(16_602, instance.logOffset)
      assertEquals(544.554171, instance.timingsMs["api_to_ready"])
      assertEquals(HostAddress("127.0.0.1", 25_620), instance.forwarded(25_565))
      assertNull(instance.forwarded(7_173))
      val sent = daemon.requests.last()
      assertEquals("POST /v1/instances", sent.toString())
      assertEquals(
          JsonParser.parseString(
              """
              {"snapshot": "snp_1", "name": "dev", "metadata": {"dev_token": "t0k3n"},
               "timeout_ms": 30000, "wait_capacity_ms": 0, "replace": false}
              """
          ),
          JsonParser.parseString(sent.text),
      )
    }
  }

  @Test
  fun `a spawn request never prints its token`() {
    val metadata = JsonObject().apply { addProperty("dev_token", "t0k3n") }

    assertFalse("t0k3n" in SpawnRequest("snp_1", metadata = metadata).toString())
  }

  @Test
  fun `a reset answers with the new server`() {
    withClient({ json(fixture("instance-reset.json")) }) { client, daemon ->
      val instance = client.resetInstance("ins_old", timeoutMs = 5_000)

      assertEquals("ins_01M9XHW8MZ00WR18YK07P7XTYX", instance.id)
      assertNull(instance.cutOff)
      val sent = daemon.requests.single()
      assertEquals("POST /v1/instances/ins_old/reset", sent.toString())
      assertEquals("""{"timeout_ms":5000}""", sent.text)
      client.resetInstance("ins_old", timeoutMs = 5_000, snapshot = "snp_2")
      val another = """{"timeout_ms":5000,"snapshot":"snp_2","wait_capacity_ms":0}"""
      assertEquals(another, daemon.requests.last().text, "and waits for no room")
    }
  }

  @Test
  fun `kills a server, gone or not`() {
    withClient({ json(fixture("instance-killed.json")) }) { client, daemon ->
      client.killInstance("my server/+")

      assertEquals(
          "DELETE /v1/instances/my%20server%2F%2B?ignore_missing=true",
          daemon.requests.single().toString(),
      )
    }
  }

  @Test
  fun `asks after a server by its id`() {
    withClient({ json(fixture("instance.json")) }) { client, daemon ->
      val instance = client.getInstance("ins_1")!!

      assertEquals("GET /v1/instances/ins_1", daemon.requests.single().toString())
      assertTrue(instance.isUp)
      assertEquals("127.0.0.1:25621", instance.forwarded(7173).toString())
      assertFalse(instance.copy(state = "crashed").isUp)
    }
  }

  @Test
  fun `a server that is gone is none, and any other refusal is an error`() {
    withClient({ json(fixture("error-not-found.json"), status = 404) }) { client, _ ->
      assertNull(client.getInstance("ins_x"))
    }
    withClient({ json(fixture("error-unknown-field.json"), status = 400) }) { client, _ ->
      assertThrows(PropelApiException::class.java) { client.getInstance("ins_x") }
    }
  }

  @Test
  fun `removes a snapshot, gone or not`() {
    withClient({ json(fixture("snapshot-removed.json")) }) { client, daemon ->
      client.removeSnapshot("snp_1")
      assertEquals("DELETE /v1/snapshots/snp_1", daemon.requests.single().toString())
    }
    withClient({ json(fixture("error-not-found.json"), status = 404) }) { client, _ ->
      client.removeSnapshot("snp_x")
    }
    withClient({ json(fixture("error-unknown-field.json"), status = 400) }) { client, _ ->
      assertThrows(PropelApiException::class.java) { client.removeSnapshot("snp_x") }
    }
  }

  @Test
  fun `a snapshot is cooled where that is possible, and it never fails`() {
    fun daemon(features: String, status: Int = 200) = { request: FakePropelDaemon.Request ->
      if (request.method == "GET") json("""{"status":"ok","api":1,"features":[$features]}""")
      else json("""{"id":"snp_1","hot":"leaving"}""", status)
    }
    withClient(daemon("\"snapshots.cool\"")) { client, daemon ->
      client.coolSnapshot("snp_1")
      assertEquals("POST /v1/snapshots/snp_1/cool", daemon.requests.last().toString())
    }
    withClient(daemon("")) { client, daemon ->
      client.coolSnapshot("snp_1")
      assertEquals(listOf("GET /v1/health"), daemon.requests.map { it.toString() })
    }
    withClient(daemon("\"snapshots.cool\"", status = 409)) { client, _ ->
      client.coolSnapshot("snp_1")
    }
  }

  /** The answer is made of two captured ones, in the shape that Propel's API document has. */
  @Test
  fun `a checkpoint answers with the snapshot and the server that goes on`() {
    val built = JsonParser.parseString(fixture("build-cached.ndjson").lines()[2]).asJsonObject
    val answer =
        """{"snapshot":${built.get("snapshot")},"instance":${fixture("instance-reset.json")},""" +
            """"forks":[],"timings_ms":{"blink":412.5,"total":1200.1}}"""
    withClient({ json(answer, status = 201) }) { client, daemon ->
      val taken = client.checkpointInstance("ins_old", "dev-l1-0123", timeoutMs = 5_000)

      assertEquals(built.getAsJsonObject("snapshot").get("id").asString, taken.snapshot.id)
      assertEquals("ins_01M9XHW8MZ00WR18YK07P7XTYX", taken.instance.id)
      val sent = daemon.requests.single()
      assertEquals("POST /v1/instances/ins_old/checkpoint", sent.toString())
      assertEquals("""{"name":"dev-l1-0123","timeout_ms":5000}""", sent.text)
    }
  }

  @Test
  fun `an address is written as others read it`() {
    for (address in listOf("127.0.0.1:25565", "[::1]:25565")) {
      assertEquals(address, HostAddress.parse(address).toString())
    }
  }

  @Test
  fun `decodes the real answer for a server that isn't there`() {
    withClient({ json(fixture("error-not-found.json"), status = 404) }) { client, _ ->
      val e = assertThrows(PropelApiException::class.java) { client.resetInstance("ins_x") }

      assertEquals(404, e.status)
      assertEquals(PropelApiException.NOT_FOUND, e.code)
      assertEquals("instance", e.details?.get("kind")?.asString)
    }
  }

  @Test
  fun `replaces the metadata and learns its version`() {
    withClient({ json(fixture("metadata-version.json")) }) { client, daemon ->
      val metadata = JsonObject().apply { addProperty("deploy_pending", true) }

      assertEquals(2, client.setMetadata("ins_1", metadata))
      assertEquals("PUT /v1/instances/ins_1/metadata", daemon.requests.single().toString())
      assertEquals("""{"deploy_pending":true}""", daemon.requests.single().text)
    }
  }

  @Test
  fun `metadata without a version is not an answer`() {
    withClient({ json("{}") }) { client, _ ->
      assertThrows(PropelProtocolException::class.java) {
        client.setMetadata("ins_1", JsonObject())
      }
    }
  }

  // ── Logs ────────────────────────────────────────────────────────────

  @Test
  fun `reads the real log to its end`() {
    val lines = CopyOnWriteArrayList<LogLine>()
    val answer = { _: Request -> ndjson { it(fixture("logs.ndjson")) } }
    withClient(answer) { client, daemon ->
      client.streamLogs("ins_1", follow = false, from = 0, onLine = lines::add).use { log ->
        assertTrue(log.join(5_000))
        assertNull(log.failure)
        assertFalse(log.isRunning)
      }

      assertEquals(12, lines.size)
      assertEquals(LogLine(276, 313, "Starting org.bukkit.craftbukkit.Main"), lines[2])
      assertEquals(
          "GET /v1/instances/ins_1/logs?follow=false&from=0",
          daemon.requests.single().toString(),
      )
    }
  }

  @Test
  fun `a followed log skips keepalives and ends when it is closed`() {
    val hungUp = CountDownLatch(1)
    val arrived = CountDownLatch(1)
    val lines = CopyOnWriteArrayList<LogLine>()
    val answer = { _: Request ->
      ndjson { send ->
        send(fixture("logs-follow-keepalive.ndjson"))
        send("not json\n")
        send(fixture("logs.ndjson").lines().first() + "\n")
        try {
          while (true) {
            send("\n")
            Thread.sleep(20)
          }
        } catch (e: IOException) {
          hungUp.countDown()
          throw e
        }
      }
    }
    withClient(answer) { client, daemon ->
      val log =
          client.streamLogs("ins_1") {
            lines += it
            arrived.countDown()
          }
      assertTrue(arrived.await(5, TimeUnit.SECONDS))
      assertTrue(log.isRunning)
      assertFalse(log.join(50))

      log.close()

      assertFalse(log.isRunning)
      assertNull(log.failure, "closing it is not a failure")
      assertEquals(1, lines.size)
      assertTrue(hungUp.await(5, TimeUnit.SECONDS))
      assertEquals("GET /v1/instances/ins_1/logs?follow=true", "${daemon.requests.single()}")
    }
  }

  @Test
  fun `a log can be closed by the line that was waited for`() {
    val answer = { _: Request -> ndjson { it(fixture("logs.ndjson")) } }
    withClient(answer) { client, _ ->
      val lines = CopyOnWriteArrayList<LogLine>()
      val handle = AtomicReference<LogStream>()
      val assigned = CountDownLatch(1)
      val log =
          client.streamLogs("ins_1") {
            assigned.await()
            lines += it
            handle.get().close()
          }
      handle.set(log)
      assigned.countDown()

      assertTrue(log.join(5_000))
      assertEquals(1, lines.size)
    }
  }

  @Test
  fun `a log that breaks off says why`() {
    val started = CountDownLatch(1)
    val answer = { _: Request ->
      Reply { out ->
        out.write((head(200, "content-length: 1000") + "\n").toByteArray())
        out.flush()
        started.await(5, TimeUnit.SECONDS)
      }
    }
    withClient(answer) { client, _ ->
      val log = client.streamLogs("ins_1") {}
      started.countDown()

      assertTrue(log.join(5_000))
      assertNotNull(log.failure)
    }
  }

  @Test
  fun `the log of a server that isn't there is an error at once`() {
    withClient({ json(fixture("error-not-found.json"), status = 404) }) { client, _ ->
      val e = assertThrows(PropelApiException::class.java) { client.streamLogs("ins_x") {} }

      assertEquals(PropelApiException.NOT_FOUND, e.code)
    }
  }
}

class PropelClientOverTcpTest : PropelClientContract() {
  override fun daemon(answer: (Request) -> Reply) = FakePropelDaemon.tcp(answer)
}

class PropelClientOverUnixSocketTest : PropelClientContract() {
  override fun daemon(answer: (Request) -> Reply) = unixDaemon(answer)
}
