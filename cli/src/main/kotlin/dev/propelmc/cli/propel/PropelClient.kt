package dev.propelmc.cli.propel

import com.google.gson.FieldNamingPolicy
import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParseException
import dev.propelmc.cli.Versions
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.URLEncoder

/**
 * A client for Propel's HTTP API, which is all Propel Dev knows of Propel. Every call blocks, can
 * be interrupted, and throws a [PropelException] when it fails.
 */
internal class PropelClient(
    private val target: PropelTarget,
    private val token: String?,
    private val transport: PropelTransport = PropelTransport.to(target),
    private val timeouts: Timeouts = Timeouts(),
) : AutoCloseable {

  /** As long as Propel's own client waits. */
  class Timeouts(
      /** For an answer to start. A spawn answers only when its server is ready. */
      val callMs: Long = 600_000,
      /** For the next byte. Propel sends something every 10 s at the latest. */
      val idleMs: Long = 60_000,
      /** For what Propel answers at once, so a hung daemon does not stall a session for minutes. */
      val healthMs: Long = 10_000,
  )

  /** What the runtime offers, as its last [health] said; asks for that when nobody has yet. */
  @Volatile private var known: Features? = null

  fun health(): Health =
      read<Health>(
              call(
                  request(
                      "GET",
                      "/v1/health",
                      headerTimeoutMs = minOf(timeouts.callMs, timeouts.healthMs),
                  )
              )
          )
          .also { known = it.features() }

  /** What this runtime offers. Asks it once, unless [health] has been. */
  val features: Features
    get() = known ?: health().features()

  fun hasBlob(sha256: String): Boolean =
      exchange(request("HEAD", "/v1/blobs/sha256:$sha256")) { response ->
        when {
          response.status == HTTP_NOT_FOUND -> false
          response.isSuccess -> true
          else -> throw errorFrom(response)
        }
      }

  /** Stores a blob. Propel checks it against [sha256] and keeps nothing when that is wrong. */
  fun uploadBlob(sha256: String, body: RequestBody): StoredBlob =
      read(
          call(
              "POST",
              "/v1/blobs",
              body = body,
              headers = mapOf("Content-Type" to OCTETS, "Propel-Sha256" to "sha256:$sha256"),
          )
      )

  /** Stores a blob unless Propel has it already. Returns whether it had to be sent. */
  fun ensureBlob(blob: Blob): Boolean {
    if (hasBlob(blob.sha256)) return false
    uploadBlob(blob.sha256, blob.body)
    return true
  }

  /**
   * Writes a blob to [out]. One that is not there is [PropelApiException.NOT_FOUND]. What arrives
   * is the caller's to check.
   */
  fun downloadBlob(sha256: String, out: OutputStream) {
    val download = request("GET", "/v1/blobs/sha256:$sha256", headers = mapOf("Accept" to OCTETS))
    val failure =
        exchange(download) { response ->
          if (!response.isSuccess) throw errorFrom(response)
          copy(response.body, out)
        }
    failure?.let { throw it }
  }

  /** Returns why [out] did not take it, which is not Propel's fault and must not look like it. */
  private fun copy(body: InputStream, out: OutputStream): IOException? {
    val buffer = ByteArray(COPY_BUFFER)
    while (true) {
      val count = body.read(buffer)
      if (count < 0) return null
      try {
        out.write(buffer, 0, count)
      } catch (e: IOException) {
        return e
      }
    }
  }

  /**
   * Has Propel get plugins from where they are published. Returns their jars in the request's
   * order, each of which [downloadBlob] then has.
   */
  fun resolvePlugins(request: ResolvePluginsRequest): List<ResolvedPlugin> {
    val answer = call(jsonRequest("POST", "/v1/plugins/resolve", gson.toJsonTree(request)))
    val plugins = read<ResolvedPlugins>(answer).plugins
    if (plugins.size != request.plugins.size || !plugins.all { it.isSound }) {
      throw PropelProtocolException("Propel did not say which jars the plugins are")
    }
    return plugins
  }

  /**
   * Builds a snapshot, or finds the identical one that is there already. [onProgress] hears of each
   * step, and every two seconds that the current one is still going. Interrupting the calling
   * thread cancels the build.
   */
  fun createSnapshot(
      request: CreateSnapshotRequest,
      onProgress: (BuildProgress) -> Unit = {},
  ): Snapshot =
      exchange(jsonRequest("POST", "/v1/snapshots", gson.toJsonTree(request), accept = NDJSON)) {
          response ->
        if (!response.isSuccess) throw errorFrom(response)
        val lines = response.body.bufferedReader()
        // A cached snapshot may come as one document, which is the same as a stream of one line.
        generateSequence { lines.readLine() }
            .filter { it.isNotEmpty() }
            .firstNotNullOfOrNull { buildResult(it, onProgress) }
            ?: throw PropelProtocolException("Propel ended the build without a result")
      }

  private fun buildResult(line: String, onProgress: (BuildProgress) -> Unit): Snapshot? {
    val event = read<JsonObject>(line)
    return when (event.primitive("event")) {
      "progress" -> {
        onProgress(read(line))
        null
      }
      "result" -> read<Snapshot>(event.get("snapshot").toString())
      "error" -> throw apiError(status = null, event.get("error"))
      else -> null // An event this build does not know.
    }
  }

  /** Restores a server and waits until it answers. */
  fun spawnInstance(request: SpawnRequest): Instance {
    val body = gson.toJsonTree(request).asJsonObject
    // By this `propel status` and the other modules know whose it is.
    if (features.knowsOwners) body.addProperty("owner", OWNER)
    val budget = request.timeoutMs + request.waitCapacityMs
    return read(call(jsonRequest("POST", "/v1/instances", body, budgetMs = budget)))
  }

  /**
   * Replaces a server with a fresh one from the same snapshot, at the same address, which keeps its
   * name and its metadata. The answer has a new id; the old one is gone.
   *
   * With a runtime that [has it][Features.resetsIntoSnapshots], the fresh one can be from another
   * [snapshot]. Propel refuses that at once when there is no room for what it needs beyond the old
   * one, or anything else is in its way, and then the old one is still there.
   */
  fun resetInstance(
      id: String,
      timeoutMs: Long = SpawnRequest.DEFAULT_READY_TIMEOUT_MS,
      snapshot: String? = null,
  ): Instance {
    val body = JsonObject().apply { addProperty("timeout_ms", timeoutMs) }
    if (snapshot != null) {
      body.addProperty("snapshot", snapshot)
      body.addProperty("wait_capacity_ms", 0)
    }
    // It waits that long twice: for room, and for the server to answer.
    val budget = 2 * timeoutMs
    return read(call(jsonRequest("POST", "${instance(id)}/reset", body, budgetMs = budget)))
  }

  /**
   * Streams a server's log to [onLine], on another thread, until the server ends or the stream is
   * closed. Starts where the snapshot was taken, or at the offset [from].
   */
  fun streamLogs(
      id: String,
      follow: Boolean = true,
      from: Long? = null,
      onLine: (LogLine) -> Unit,
  ): LogStream {
    val start = from?.let { "&from=$it" }.orEmpty()
    val response = open(request("GET", "${instance(id)}/logs?follow=$follow$start"))
    if (!response.isSuccess) throw response.use { reading { errorFrom(it) } }
    return LogStream(response, onLine) { line ->
      try {
        gson.fromJson(line, LogLine::class.java)
      } catch (_: JsonParseException) {
        null // One unreadable line is no reason to stop showing the log.
      }
    }
  }

  /** A server that lives, or null when there is none of that id any more. */
  fun getInstance(id: String): Instance? = find(instance(id))

  /**
   * Has a server's console run a line, and returns what it logged: up to the first line that
   * matches the regular expression [ExecRequest.expect], or until it goes quiet without one. Waits
   * for [ExecRequest.timeoutMs], after which it is [PropelApiException.EXPECT_NOT_MATCHED].
   */
  fun exec(id: String, request: ExecRequest): ExecResult {
    val body = gson.toJsonTree(request)
    return read(
        call(jsonRequest("POST", "${instance(id)}/exec", body, budgetMs = request.timeoutMs))
    )
  }

  /** Stops a server. One that is gone already is fine. */
  fun killInstance(id: String) {
    call("DELETE", "${instance(id)}?ignore_missing=true")
  }

  /**
   * Takes a snapshot of a server as it is, under [name], and has the server go on from it. That one
   * has a new id; the old one is gone.
   */
  fun checkpointInstance(
      id: String,
      name: String,
      timeoutMs: Long = SpawnRequest.DEFAULT_READY_TIMEOUT_MS,
  ): Checkpoint {
    val body =
        JsonObject().apply {
          addProperty("name", name)
          addProperty("timeout_ms", timeoutMs)
        }
    val budget = CHECKPOINT_STEPS * timeoutMs
    return read(call(jsonRequest("POST", "${instance(id)}/checkpoint", body, budgetMs = budget)))
  }

  /**
   * The snapshot of that id, usable or not, or null when there is none. By a name, it is the newest
   * usable one of those that have it, if there is one.
   */
  fun getSnapshot(idOrName: String): Snapshot? = find(snapshot(idOrName))

  /** Removes a snapshot that no server runs from any more. One that is gone already is fine. */
  fun removeSnapshot(id: String) =
      exchange(request("DELETE", snapshot(id))) { response ->
        if (!response.isSuccess && response.status != HTTP_NOT_FOUND) throw errorFrom(response)
      }

  /**
   * Says that no server is to come from a snapshot for now, so that it need not stay in memory. It
   * is still there, and the next server from it takes half a second longer. Propel keeps one that
   * somebody else's server runs from, and drops the others by itself if it is not told, so this
   * never fails.
   */
  fun coolSnapshot(id: String) {
    try {
      if (!features.coolsSnapshots) return
      val limit = minOf(timeouts.callMs, timeouts.healthMs)
      call(request("POST", "${snapshot(id)}/cool", headerTimeoutMs = limit))
    } catch (_: PropelException) {
      // What is wrong with Propel, the next call that matters says.
    }
  }

  /** Replaces what the server's metadata service answers. Returns the new version. */
  fun setMetadata(id: String, metadata: JsonElement): Long {
    val answer = call(jsonRequest("PUT", "${instance(id)}/metadata", metadata))
    return read<JsonObject>(answer).get("version")?.asLong
        ?: throw PropelProtocolException("Propel did not say which version the metadata is")
  }

  override fun close() = transport.close()

  // ── Requests ────────────────────────────────────────────────────────

  private fun instance(id: String) = "/v1/instances/${encode(id)}"

  private fun request(
      method: String,
      path: String,
      body: RequestBody? = null,
      headers: Map<String, String> = emptyMap(),
      budgetMs: Long = 0,
      headerTimeoutMs: Long? = null,
  ): TransportRequest {
    val all = buildMap {
      put("Accept", JSON)
      put("User-Agent", "propel-dev/${Versions.propelDev()}")
      token?.let { put("Authorization", "Bearer $it") }
      putAll(headers)
    }
    val headerTimeout = headerTimeoutMs ?: maxOf(timeouts.callMs, budgetMs + BUDGET_MARGIN_MS)
    return TransportRequest(method, path, all, body, headerTimeout, timeouts.idleMs)
  }

  private fun jsonRequest(
      method: String,
      path: String,
      body: JsonElement,
      accept: String = JSON,
      budgetMs: Long = 0,
  ) =
      request(
          method,
          path,
          RequestBody.of(gson.toJson(body).toByteArray()),
          mapOf("Content-Type" to JSON, "Accept" to accept),
          budgetMs,
      )

  private fun call(
      method: String,
      path: String,
      body: RequestBody? = null,
      headers: Map<String, String> = emptyMap(),
  ): String = call(request(method, path, body, headers))

  /** The body of a successful answer. */
  private fun call(request: TransportRequest): String =
      exchange(request) { response ->
        if (!response.isSuccess) throw errorFrom(response)
        response.body.readBytes().decodeToString()
      }

  /** What is at [path], or null when there is nothing. */
  private inline fun <reified T : Any> find(path: String): T? =
      exchange(request("GET", path)) { response ->
        when {
          response.status == HTTP_NOT_FOUND -> null
          response.isSuccess -> read<T>(response.body.readBytes().decodeToString())
          else -> throw errorFrom(response)
        }
      }

  private fun <T> exchange(request: TransportRequest, handle: (TransportResponse) -> T): T =
      open(request).use { response -> reading { handle(response) } }

  private fun open(request: TransportRequest): TransportResponse {
    val response = reading { transport.send(request) }
    when (val api = response.headers["propel-api"]) {
      API_VERSION -> return response
      null -> {
        response.close()
        throw PropelUnreachableException("$target answers, but it is not a Propel daemon")
      }
      else -> {
        response.close()
        throw PropelProtocolException(
            "Propel at $target speaks version $api of its API, Propel Dev speaks $API_VERSION"
        )
      }
    }
  }

  /** Runs [block], which talks to the daemon, and says what a failure of the connection means. */
  private fun <T> reading(block: () -> T): T =
      try {
        block()
      } catch (e: PropelException) {
        throw e
      } catch (e: IOException) {
        // Both transports report an interrupt as a broken connection and keep the flag.
        if (Thread.interrupted()) throw InterruptedException("interrupted").initCause(e)
        throw PropelUnreachableException(
            "No answer from Propel at $target: ${e.message ?: e.javaClass.simpleName}",
            e,
        )
      }

  // ── Answers ─────────────────────────────────────────────────────────

  private val TransportResponse.isSuccess
    get() = status in HTTP_SUCCESS

  private fun errorFrom(response: TransportResponse): PropelApiException {
    val text = response.body.readNBytes(MAX_ERROR_BYTES).decodeToString()
    val error =
        try {
          gson.fromJson(text, JsonObject::class.java)?.get("error")
        } catch (_: JsonParseException) {
          null
        }
    return apiError(response.status, error)
  }

  private inline fun <reified T> read(json: String): T =
      try {
        gson.fromJson(json, T::class.java)
      } catch (e: JsonParseException) {
        throw PropelProtocolException("Propel's answer could not be read: ${e.message}", e)
      } ?: throw PropelProtocolException("Propel's answer was empty")

  companion object {
    /**
     * The version of the runtime's API that this build speaks, in its `Propel-Api` header and in
     * `connect --json`'s `api`. `scripts/module-manifest.sh` says the same as `engine.api`.
     */
    const val API_VERSION = "1"

    /** Whose the servers are that this starts: the module's name, as `propel` has it. */
    private const val OWNER = "dev"

    /**
     * The `error` of an answer in Propel's shape, `{code, message, retryable, details}`. [status]
     * is null where no HTTP answer carried it, as from `connect`.
     */
    internal fun apiError(
        status: Int?,
        error: JsonElement?,
        fallbackMessage: String = "Propel answered with an error (HTTP $status)",
    ): PropelApiException {
      val body = error?.takeIf { it.isJsonObject }?.asJsonObject ?: JsonObject()
      val fallback =
          if (status == HTTP_UNAUTHORIZED) PropelApiException.UNAUTHORIZED
          else PropelApiException.UNKNOWN
      return PropelApiException(
          status = status,
          code = body.primitive("code") ?: fallback,
          message = body.primitive("message") ?: fallbackMessage,
          retryable = body.primitive("retryable").toBoolean(),
          details = body.get("details")?.takeIf { it.isJsonObject }?.asJsonObject,
      )
    }

    private const val JSON = "application/json"
    private const val NDJSON = "application/x-ndjson"
    private const val OCTETS = "application/octet-stream"
    private val HTTP_SUCCESS = 200..299
    private const val HTTP_UNAUTHORIZED = 401
    private const val HTTP_NOT_FOUND = 404
    private const val COPY_BUFFER = 1 shl 16
    private const val BUDGET_MARGIN_MS = 60_000L

    /** A checkpoint may wait for room and for its server as a reset does, and for the disk. */
    private const val CHECKPOINT_STEPS = 3
    private const val MAX_ERROR_BYTES = 1 shl 20

    private val gson: Gson =
        GsonBuilder()
            .setFieldNamingPolicy(FieldNamingPolicy.LOWER_CASE_WITH_UNDERSCORES)
            .disableHtmlEscaping()
            .create()
  }
}

private fun JsonObject.primitive(name: String): String? =
    get(name)?.takeIf { it.isJsonPrimitive }?.asString

private fun snapshot(idOrName: String) = "/v1/snapshots/${encode(idOrName)}"

/** Percent-encodes one path segment; [URLEncoder] is for forms, where a space is a plus. */
private fun encode(segment: String) = URLEncoder.encode(segment, Charsets.UTF_8).replace("+", "%20")
