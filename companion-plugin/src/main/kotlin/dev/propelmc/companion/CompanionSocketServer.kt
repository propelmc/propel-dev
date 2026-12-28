package dev.propelmc.companion

import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParseException
import com.google.gson.JsonPrimitive
import dev.propelmc.companion.host.HostInstallPluginsRequest
import dev.propelmc.companion.host.HostLoadReport
import dev.propelmc.companion.host.HostLoadRequest
import dev.propelmc.companion.host.HostPluginsInstalled
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.logging.Logger

/**
 * What the companion sends to the CLI over the socket. [CompanionSocketServer] implements it; the
 * message handler depends on this interface so tests can record sends without a live socket.
 */
interface CompanionIpc {
  /** Terminal answer to a `load` request. */
  fun sendReport(report: HostLoadReport)

  /** Terminal answer to an `instantSwap` request. */
  fun sendInstantReport(report: HostInstantSwapReport)

  /** The world save requested by a `saving` status finished. */
  fun sendSaveComplete()

  /** Streamed load stage for [requestId] (`loading` today). */
  fun sendLoadProgress(requestId: String, stage: String)

  /** Terminal answer to a `worldRefresh` or `worldWarmup` request. */
  fun sendWorldReport(report: HostWorldReport)

  /** Terminal answer to a `pushFiles` request. */
  fun sendFilesPushed(report: HostFilesPushed)

  /** Terminal answer to an `installPlugins` request. */
  fun sendPluginsInstalled(report: HostPluginsInstalled)

  /** Answer to a `pullDelta` request, with the bundle that follows it. Blocks until it is sent. */
  fun sendFilesDelta(header: HostFilesDelta, bundle: File?)
}

/**
 * What the CLI asks of the companion, one callback per message type. They fire on the connection's
 * reader thread.
 */
class CompanionMessages(
    val onStatus: (CompanionSocketServer.StatusUpdate) -> Unit = {},
    val onLoad: (HostLoadRequest) -> Unit = {},
    val onInstantSwap: (HostInstantSwapRequest) -> Unit = {},
    val onWorldRefresh: (HostWorldRefreshRequest) -> Unit = {},
    val onWorldWarmup: (HostWorldWarmupRequest) -> Unit = {},
    /** The files come as the stream, which is only there during the call. */
    val onPushFiles: (HostPushFilesRequest, InputStream) -> Unit = { _, _ -> },
    /** As for [onPushFiles]. */
    val onInstallPlugins: (HostInstallPluginsRequest, InputStream) -> Unit = { _, _ -> },
    val onPullDelta: (HostPullDeltaRequest) -> Unit = {},
    val onDeployComplete: () -> Unit = {},
    val onDeployFailed: () -> Unit = {},
)

/**
 * The companion's side of the CLI↔companion socket: a TCP server on a fixed guest port, which
 * Propel forwards to a port on the developer's loopback. NDJSON wire format — one JSON object per
 * line, UTF-8, discriminated by `type`, where a line with a `payload` is followed by that many raw
 * bytes (see [FrameReader]). Mirror of the CLI's `CompanionWire`; the modules share no code, so
 * shape changes must land on both sides (and bump [PROTOCOL_VERSION]).
 *
 * It binds every interface because the forward arrives on the guest's network address, not its
 * loopback.
 *
 * A connection authenticates with the session's token, read through [tokenProvider] on every
 * handshake. The server is already listening inside the base snapshot, which holds no token: until
 * the provider has one, every connection is dropped. One client at a time: a newly authenticated
 * connection replaces the previous one, which is how the CLI re-dials.
 *
 * Threading: [messages] fire on the connection's reader thread — the caller is responsible for
 * hopping to the server main thread. Sends are serialized on an internal lock and may come from any
 * thread. The server-readiness latch ([markServerReady]) is streamed as an explicit `ready` event
 * AND snapshotted into the welcome reply, because the CLI may connect before or after
 * `ServerLoadEvent` fires.
 */
class CompanionSocketServer(
    private val logger: Logger,
    /** The token this session's CLI presents, or null while there is none. Any thread. */
    private val tokenProvider: () -> String?,
    private val messages: CompanionMessages,
    /**
     * The JVM's redefine capability, stamped into every welcome so the CLI knows the instant tier's
     * ceiling for this server. Detected once — capability is a process property.
     */
    private val capability: HostRedefineCapability = RedefineCapabilities.detect(),
    private val port: Int = DEFAULT_PORT,
    /** The plugins whose data the CLI keeps beside the developer's plugin's. Any thread. */
    private val dependencies: () -> List<String> = { emptyList() },
) : CompanionIpc, AutoCloseable {
  companion object {
    /** Mirror of the CLI's `CompanionWire.PROTOCOL_VERSION`. */
    const val PROTOCOL_VERSION = 14

    /** Mirror of the CLI's `RecipeSynthesizer.COMPANION_PORT`. */
    const val DEFAULT_PORT = 7173

    // Wire message `type` discriminators. Mirror of the CLI's CompanionWire tags; the modules share
    // no code, so a tag introduced on one side must be added on the other.
    private const val TYPE_HELLO = "hello"
    private const val TYPE_WELCOME = "welcome"
    private const val TYPE_READY = "ready"
    private const val TYPE_STATUS = "status"
    private const val TYPE_LOAD = "load"
    private const val TYPE_INSTANT_SWAP = "instantSwap"
    private const val TYPE_WORLD_REFRESH = "worldRefresh"
    private const val TYPE_WORLD_WARMUP = "worldWarmup"
    private const val TYPE_PUSH_FILES = "pushFiles"
    private const val TYPE_INSTALL_PLUGINS = "installPlugins"
    private const val TYPE_PULL_DELTA = "pullDelta"
    private const val TYPE_DEPLOY_COMPLETE = "deployComplete"
    private const val TYPE_DEPLOY_FAILED = "deployFailed"
    private const val TYPE_REPORT = "report"
    private const val TYPE_INSTANT_REPORT = "instantReport"
    private const val TYPE_WORLD_REPORT = "worldReport"
    private const val TYPE_SAVE_COMPLETE = "saveComplete"
    private const val TYPE_LOAD_PROGRESS = "loadProgress"
    private const val TYPE_FILES_PUSHED = "filesPushed"
    private const val TYPE_PLUGINS_INSTALLED = "pluginsInstalled"
    private const val TYPE_FILES_DELTA = "filesDelta"

    private const val HANDSHAKE_TIMEOUT_MS = 5_000
    private const val CLOSE_WAIT_MS = 500L

    /** A world of a hundred thousand files has a manifest of some ten megabytes. */
    private const val MAX_LINE = 1 shl 26
    private val NOTHING = ByteArray(0)
  }

  /** A decoded CLI `status` message: build state plus its optional display extras. */
  data class StatusUpdate(val state: String, val duration: String?, val message: String?)

  private val gson = Gson()
  private val writeLock = Any()
  private val bundleLock = Any()

  private var serverSocket: ServerSocket? = null
  private var acceptThread: Thread? = null

  // The single authenticated connection, guarded by writeLock. Replaced when a new client
  // authenticates; cleared when its reader hits EOF.
  private var client: Socket? = null
  private var clientWriter: OutputStream? = null

  @Volatile private var serverReady = false
  @Volatile private var closed = false

  /** Binds the socket and starts accepting. Returns the bound port; throws if it is taken. */
  fun start(): Int {
    val ss = ServerSocket()
    serverSocket = ss
    ss.reuseAddress = true
    ss.bind(InetSocketAddress(port))
    acceptThread =
        Thread(::acceptLoop, "propel-dev-ipc-accept").apply {
          isDaemon = true
          start()
        }
    return ss.localPort
  }

  /**
   * Latches server readiness (idempotent) and streams the explicit `ready` event. Called from the
   * `ServerLoadEvent` listener. The flag set and the send are held under `writeLock`, the same lock
   * [handshake] installs the client under, so a connection that races this event either observes
   * the latched flag in its welcome snapshot or receives the streamed `ready` — the signal is never
   * lost in the gap between the two.
   */
  fun markServerReady() {
    synchronized(writeLock) {
      serverReady = true
      sendLineLocked(JsonObject().apply { addProperty("type", TYPE_READY) }.toString())
    }
  }

  override fun sendReport(report: HostLoadReport) = sendTagged(report, TYPE_REPORT)

  override fun sendInstantReport(report: HostInstantSwapReport) =
      sendTagged(report, TYPE_INSTANT_REPORT)

  override fun sendWorldReport(report: HostWorldReport) = sendTagged(report, TYPE_WORLD_REPORT)

  override fun sendFilesPushed(report: HostFilesPushed) = sendTagged(report, TYPE_FILES_PUSHED)

  override fun sendPluginsInstalled(report: HostPluginsInstalled) =
      sendTagged(report, TYPE_PLUGINS_INSTALLED)

  override fun sendFilesDelta(header: HostFilesDelta, bundle: File?) =
      // One after the other, as the CLI reads each to its end.
      synchronized(bundleLock) { sendBundle(header, bundle) }

  private fun sendBundle(header: HostFilesDelta, bundle: File?) {
    // To the connection that asked, which a new one may replace halfway: that one would get chunks
    // without their beginning.
    val connection = synchronized(writeLock) { client }
    val line = tagged(header, TYPE_FILES_DELTA)
    if (!sendTo(connection, line, NOTHING, 0)) return
    if (header.status != HostTransferStatus.OK || bundle == null) return
    val frames = FrameSink { chunk, payload, length -> sendTo(connection, chunk, payload, length) }
    try {
      Chunks.send(header.requestId, frames) { out -> bundle.inputStream().use { it.copyTo(out) } }
    } catch (e: IOException) {
      logger.fine("Companion socket transfer failed: ${e.message}")
    }
  }

  private fun sendTo(to: Socket?, line: String, payload: ByteArray, length: Int): Boolean =
      synchronized(writeLock) { to != null && client === to && sendLocked(line, payload, length) }

  /** Sends a report object as its plain JSON shape plus the wire's `type` discriminator. */
  private fun sendTagged(payload: Any, type: String) = sendLine(tagged(payload, type))

  private fun tagged(payload: Any, type: String): String =
      gson.toJsonTree(payload).asJsonObject.apply { addProperty("type", type) }.toString()

  override fun sendSaveComplete() {
    sendLine(JsonObject().apply { addProperty("type", TYPE_SAVE_COMPLETE) }.toString())
  }

  override fun sendLoadProgress(requestId: String, stage: String) {
    sendLine(
        JsonObject()
            .apply {
              addProperty("type", TYPE_LOAD_PROGRESS)
              addProperty("requestId", requestId)
              addProperty("stage", stage)
            }
            .toString()
    )
  }

  private fun acceptLoop() {
    val ss = serverSocket ?: return
    while (!closed) {
      val candidate =
          try {
            ss.accept()
          } catch (_: IOException) {
            return // Socket closed — companion shutting down.
          }
      try {
        handshake(candidate)
      } catch (
          @Suppress("TooGenericExceptionCaught") // A malformed hello — bad JSON, a non-numeric
          // protocolVersion (Gson's asInt throws NumberFormatException), a truncated line — must
          // drop only this connection. Letting it escape would kill the accept loop and leave the
          // companion permanently undialable, which is exactly the CLI-can't-brick-us invariant.
          e: Exception) {
        logger.fine("Companion socket handshake failed: ${e.message}")
        try {
          candidate.close()
        } catch (_: IOException) {}
      }
    }
  }

  /**
   * Authenticates one connection: the first line must be a `hello` carrying the session's token and
   * a matching protocol version. Success replies with a `welcome` (including the server-readiness
   * snapshot), installs the connection as the active client — closing any previous one — and starts
   * its reader thread.
   *
   * When the token authenticates but the client speaks a different protocol version, we still reply
   * with a `welcome` carrying our own [PROTOCOL_VERSION] before closing without installing the
   * client, so the CLI can report an immediate protocol mismatch instead of timing out.
   */
  private fun handshake(candidate: Socket) {
    candidate.soTimeout = HANDSHAKE_TIMEOUT_MS
    candidate.tcpNoDelay = true
    val reader = FrameReader(candidate.getInputStream(), ::parse)
    val writer = candidate.getOutputStream()
    val line = reader.read()?.line ?: throw IOException("closed before hello")
    val rejection =
        when (val verdict = validateHello(line)) {
          is HelloVerdict.Rejected -> verdict.reason
          is HelloVerdict.VersionMismatch -> {
            writeWelcome(writer)
            "protocol version ${verdict.version} != $PROTOCOL_VERSION"
          }
          HelloVerdict.Accepted -> null
        }
    if (rejection != null) throw IOException(rejection)

    val previous: Socket?
    synchronized(writeLock) {
      // Snapshot readiness, write the welcome, and install the writer atomically. markServerReady()
      // takes the same lock, so it either lands in this snapshot (welcome carries serverReady=true)
      // or streams `ready` to the writer installed below — and because the welcome is written
      // before
      // the writer is published, a concurrent `ready` can never jump ahead of the welcome on the
      // wire (which would make the CLI read `ready` as its handshake reply and reject it).
      writeWelcome(writer)
      previous = client
      client = candidate
      clientWriter = writer
    }
    candidate.soTimeout = 0
    reader.maxLine = MAX_LINE

    try {
      previous?.close()
    } catch (_: IOException) {}
    Thread({ readLoop(candidate, reader) }, "propel-dev-ipc-reader").apply {
      isDaemon = true
      start()
    }
  }

  private fun writeWelcome(writer: OutputStream) {
    val welcome =
        JsonObject().apply {
          addProperty("type", TYPE_WELCOME)
          addProperty("protocolVersion", PROTOCOL_VERSION)
          addProperty("serverReady", serverReady)
          add("capability", gson.toJsonTree(capability))
          add("dependencies", gson.toJsonTree(dependencies()))
        }
    writer.write("$welcome\n".toByteArray())
  }

  private sealed interface HelloVerdict {
    data object Accepted : HelloVerdict

    data class VersionMismatch(val version: Int) : HelloVerdict

    data class Rejected(val reason: String) : HelloVerdict
  }

  /** Classifies a client's opening `hello` line. */
  private fun validateHello(line: String): HelloVerdict {
    val hello =
        try {
          gson.fromJson(line, JsonObject::class.java)
        } catch (e: JsonParseException) {
          return HelloVerdict.Rejected("malformed hello: ${e.message}")
        } ?: return HelloVerdict.Rejected("empty hello")
    // Guard the numeric read explicitly: a non-numeric primitive (a string/boolean protocolVersion
    // from a buggy or skewed CLI) would otherwise make Gson's asInt throw NumberFormatException.
    val version = (hello.get("protocolVersion") as? JsonPrimitive)?.takeIf { it.isNumber }?.asInt
    return when {
      hello.string("type") != TYPE_HELLO -> HelloVerdict.Rejected("first message was not hello")
      !tokenMatches(hello.string("token").orEmpty()) ->
          HelloVerdict.Rejected("token mismatch, or no session token yet")
      version == null -> HelloVerdict.Rejected("missing or non-numeric protocolVersion")
      version != PROTOCOL_VERSION -> HelloVerdict.VersionMismatch(version)
      else -> HelloVerdict.Accepted
    }
  }

  private fun tokenMatches(presented: String): Boolean {
    val expected = tokenProvider()?.takeIf { it.isNotBlank() } ?: return false
    return MessageDigest.isEqual(presented.toByteArray(), expected.toByteArray())
  }

  private fun JsonObject.string(key: String): String? =
      get(key)?.takeIf { it.isJsonPrimitive }?.asString

  /**
   * Reads and dispatches CLI messages until the connection drops. Unknown or malformed lines are
   * logged and skipped — a newer CLI must not be able to kill the companion's endpoint.
   */
  private fun readLoop(connection: Socket, reader: FrameReader) {
    try {
      while (true) {
        dispatch(reader, reader.read() ?: break)
      }
    } catch (_: IOException) {
      // Dropped connection — fall through to cleanup.
    } finally {
      // In a finally: the cleanup must run even if a dispatch escapes despite the guard below,
      // or this connection stays installed as the active client and every later send writes into
      // a socket nobody is reading.
      synchronized(writeLock) {
        if (client === connection) {
          client = null
          clientWriter = null
        }
      }
      try {
        connection.close()
      } catch (_: IOException) {}
    }
  }

  /**
   * Decodes one CLI message and hands it to its callback. Malformed JSON is logged and skipped;
   * anything the *callback* throws is logged and skipped too. The callbacks hop onto the server
   * main thread via `scheduler.runTask`, which throws `IllegalPluginAccessException` once the
   * plugin is disabled — a Ctrl-C mid-rebuild does exactly that — and letting it escape would kill
   * the reader thread. Same invariant as the accept loop: a CLI message can never brick the
   * endpoint.
   */
  private fun dispatch(reader: FrameReader, frame: Frame) {
    try {
      dispatchDecoded(reader, frame)
    } catch (e: IOException) {
      throw e // The connection itself, which nothing can be read from any more.
    } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
      logger.fine("Companion socket dispatch failed: ${e.javaClass.simpleName}: ${e.message}")
    }
  }

  /** The messages that are nothing but their type. */
  private val signals =
      mapOf(
          TYPE_DEPLOY_COMPLETE to messages.onDeployComplete,
          TYPE_DEPLOY_FAILED to messages.onDeployFailed,
      )

  private fun dispatchDecoded(reader: FrameReader, frame: Frame) {
    val obj = frame.message ?: return
    try {
      when (val type = obj.string("type")) {
        TYPE_STATUS -> decodeStatus(obj)?.let(messages.onStatus)
        TYPE_LOAD -> messages.onLoad(gson.fromJson(obj, HostLoadRequest::class.java))
        TYPE_INSTANT_SWAP ->
            messages.onInstantSwap(gson.fromJson(obj, HostInstantSwapRequest::class.java))
        TYPE_WORLD_REFRESH ->
            messages.onWorldRefresh(gson.fromJson(obj, HostWorldRefreshRequest::class.java))
        TYPE_WORLD_WARMUP ->
            messages.onWorldWarmup(gson.fromJson(obj, HostWorldWarmupRequest::class.java))
        TYPE_PUSH_FILES ->
            receiveFiles(reader, obj) {
              messages.onPushFiles(gson.fromJson(obj, HostPushFilesRequest::class.java), it)
            }
        TYPE_INSTALL_PLUGINS ->
            receiveFiles(reader, obj) {
              val request = gson.fromJson(obj, HostInstallPluginsRequest::class.java)
              messages.onInstallPlugins(request, it)
            }
        TYPE_PULL_DELTA ->
            messages.onPullDelta(gson.fromJson(obj, HostPullDeltaRequest::class.java))
        Chunks.TYPE -> {} // Of a transfer that was broken off.
        else -> signals[type]?.invoke() ?: logger.fine("Unknown message type on the socket: $type")
      }
    } catch (e: JsonParseException) {
      logger.warning("Invalid companion socket message: ${e.message}")
    }
  }

  /** Has [take] read the bundle that follows [obj], and reads past what it leaves. */
  private fun receiveFiles(reader: FrameReader, obj: JsonObject, take: (InputStream) -> Unit) {
    val chunks =
        ChunkInputStream(obj.string("requestId").orEmpty(), reader::read) { dispatch(reader, it) }
    try {
      take(chunks)
    } finally {
      chunks.drain()
    }
  }

  private fun parse(line: String): JsonObject? =
      try {
        gson.fromJson(line, JsonObject::class.java)
      } catch (e: JsonParseException) {
        logger.warning("Invalid companion socket message: ${e.message}")
        null
      }

  private fun decodeStatus(obj: JsonObject): StatusUpdate? =
      obj.string("state")?.let {
        StatusUpdate(state = it, duration = obj.string("duration"), message = obj.string("message"))
      }

  /**
   * Writes one line to the active client, best-effort: no client or a failed write drops the
   * message (and the connection on failure) — the CLI's awaits resolve via their own timeouts.
   */
  private fun sendLine(line: String) {
    synchronized(writeLock) { sendLineLocked(line) }
  }

  /** [sendLine]'s body, for callers that already hold [writeLock] (e.g. [markServerReady]). */
  private fun sendLineLocked(line: String): Boolean = sendLocked(line, NOTHING, 0)

  private fun sendLocked(line: String, payload: ByteArray, length: Int): Boolean {
    val writer = clientWriter ?: return false
    try {
      writer.write("$line\n".toByteArray())
      if (length > 0) writer.write(payload, 0, length)
      return true
    } catch (e: IOException) {
      logger.fine("Companion socket send failed: ${e.message}")
      try {
        client?.close()
      } catch (_: IOException) {}
      client = null
      clientWriter = null
      return false
    }
  }

  /** Stops accepting, drops the client and leaves the port free for the next one. Idempotent. */
  override fun close() {
    closed = true
    try {
      serverSocket?.close()
    } catch (_: IOException) {}
    synchronized(writeLock) {
      try {
        client?.close()
      } catch (_: IOException) {}
      client = null
      clientWriter = null
    }
    // The system keeps the port open until a thread that waits for a connection on it has noticed.
    // One that is in a handshake instead has let go of it, and must not hold up the server.
    acceptThread?.join(CLOSE_WAIT_MS)
  }
}
