package dev.propelmc.cli.ipc

import dev.propelmc.cli.instant.CompanionLink
import dev.propelmc.cli.instant.RedefineCapability
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.IOException
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** Where the companion listens, as Propel forwards it, and the token this session gave it. */
internal data class CompanionEndpoint(val host: String, val port: Int, val token: String) {
  /** Without the token, so that a log line can never carry it. */
  override fun toString(): String = "$host:$port"
}

/**
 * The CLI's side of the companion socket. The CLI owns the connection: it dials the port Propel
 * forwards into the server, authenticates with the session's token, and then consumes the events
 * the companion streams. [endpoint] is asked on every dial and answers null while the server has no
 * address yet.
 *
 * What a connection means:
 * - An **established connection** proves the companion is alive.
 * - A **dropped connection** is the crash signal: every wait ends when it drops, or when [isAlive]
 *   says the server is gone.
 * - **Readiness is an explicit event**, never inferred from the connection. Propel's forwarder
 *   accepts connections on behalf of a server that is still starting, and even an accepted one only
 *   proves that the companion was enabled.
 *
 * One client serves one server, from its start to its reset. Thread-safe: sends are serialized on a
 * lock, and waits poll queues the reader thread fills.
 */
internal class CompanionClient(
    private val endpoint: () -> CompanionEndpoint?,
    private val tee: ProtocolTee? = null,
    private val isAlive: () -> Boolean = { true },
) : CompanionLink, AutoCloseable {
  companion object {
    private const val DIAL_POLL_INTERVAL_MS = 100L
    private const val CONNECT_ATTEMPT_TIMEOUT_MS = 500
    private const val HANDSHAKE_READ_TIMEOUT_MS = 2_000
    private const val AWAIT_POLL_INTERVAL_MS = 100L
    private const val READER_JOIN_TIMEOUT_MS = 500L
  }

  /** Outcome of [connect]'s dial loop. */
  sealed interface ConnectOutcome {
    object Connected : ConnectOutcome

    /** The companion speaks another protocol version; dialing again cannot help. */
    data class Incompatible(val message: String) : ConnectOutcome

    /** The server died before the companion ever answered. */
    object Died : ConnectOutcome

    object TimedOut : ConnectOutcome
  }

  /** Unlike any other handshake [IOException], not worth a retry: see [ConnectOutcome]. */
  private class ProtocolMismatchException(message: String) : IOException(message)

  private val lock = Any()
  private var socket: Socket? = null
  private var writer: BufferedWriter? = null
  @Volatile private var readerThread: Thread? = null

  @Volatile private var connected = false

  /**
   * True once the companion streamed `ready` (or its welcome snapshot said the server already
   * finished startup). Latched for the connection's lifetime.
   */
  @Volatile
  var serverReady: Boolean = false
    private set

  /**
   * The live JVM's redefine capability, from the welcome handshake. [RedefineCapability.NONE] until
   * authenticated — an unreachable server can't patch anything.
   */
  @Volatile
  override var capability: RedefineCapability = RedefineCapability.NONE
    private set

  private val saveCompletions = LinkedBlockingQueue<Unit>()
  private val reports = LinkedBlockingQueue<LoadReport>()
  private val instantReports = LinkedBlockingQueue<InstantSwapReport>()
  private val worldReports = LinkedBlockingQueue<WorldReport>()

  override val isConnected: Boolean
    get() = connected

  /**
   * Dials until the companion answers the handshake, every [DIAL_POLL_INTERVAL_MS], for at most
   * [timeoutMs]. Ends at once when the server dies or speaks another protocol version.
   */
  fun connect(timeoutMs: Long): ConnectOutcome {
    val deadline = System.currentTimeMillis() + timeoutMs
    while (System.currentTimeMillis() < deadline) {
      if (!isAlive()) return ConnectOutcome.Died
      try {
        val target = endpoint()
        if (target != null && tryConnect(target)) return ConnectOutcome.Connected
      } catch (e: ProtocolMismatchException) {
        return ConnectOutcome.Incompatible(e.message.orEmpty())
      }
      Thread.sleep(DIAL_POLL_INTERVAL_MS)
    }
    return ConnectOutcome.TimedOut
  }

  /**
   * One connect and handshake attempt. A refused connection, a handshake timeout or a rejected
   * token closes the socket and reports false, so [connect] retries; a [ProtocolMismatchException]
   * closes it and propagates.
   */
  private fun tryConnect(target: CompanionEndpoint): Boolean {
    val candidate = Socket()
    return try {
      candidate.connect(
          InetSocketAddress(target.host, target.port),
          CONNECT_ATTEMPT_TIMEOUT_MS,
      )
      candidate.tcpNoDelay = true
      candidate.soTimeout = HANDSHAKE_READ_TIMEOUT_MS
      val out = BufferedWriter(OutputStreamWriter(candidate.getOutputStream(), Charsets.UTF_8))
      val reader = BufferedReader(InputStreamReader(candidate.getInputStream(), Charsets.UTF_8))
      val welcome = performHandshake(target, out, reader)
      candidate.soTimeout = 0
      if (welcome.serverReady) serverReady = true
      synchronized(lock) {
        socket = candidate
        writer = out
        // Publish the capability BEFORE flipping `connected`: every reader gates on isConnected,
        // so setting it afterwards leaves a window where another thread sees a live connection
        // whose capability still reads NONE.
        capability = welcome.capability
        connected = true
      }
      readerThread =
          Thread({ readLoop(reader) }, "companion-ipc-reader").apply {
            isDaemon = true
            start()
          }
      true
    } catch (e: ProtocolMismatchException) {
      try {
        candidate.close()
      } catch (_: IOException) {}
      throw e
    } catch (_: IOException) {
      try {
        candidate.close()
      } catch (_: IOException) {}
      false
    }
  }

  /**
   * Sends the hello and validates the companion's welcome. An unreadable/garbage reply throws
   * [IOException] (retryable — likely a port squatter); a decodable welcome with the wrong protocol
   * version throws [ProtocolMismatchException] (not retryable).
   */
  private fun performHandshake(
      target: CompanionEndpoint,
      out: BufferedWriter,
      reader: BufferedReader,
  ): CompanionEvent.Welcome {
    val hello = CompanionWire.encodeHello(target.token)
    out.write(hello)
    out.write("\n")
    out.flush()
    tee?.record(ProtocolTee.SEND, hello)
    val line = reader.readLine() ?: throw IOException("companion closed during handshake")
    tee?.record(ProtocolTee.RECV, line)
    return parseWelcome(line)
  }

  /** Decodes and version-checks the welcome line. See [performHandshake] for the throw contract. */
  private fun parseWelcome(line: String): CompanionEvent.Welcome {
    val welcome =
        CompanionWire.decode(line) as? CompanionEvent.Welcome
            ?: throw IOException("invalid handshake reply: $line")
    if (welcome.protocolVersion != CompanionWire.PROTOCOL_VERSION) {
      throw ProtocolMismatchException(
          "the companion in the base snapshot speaks protocol ${welcome.protocolVersion}, this " +
              "CLI speaks ${CompanionWire.PROTOCOL_VERSION}: the snapshot must be built again"
      )
    }
    return welcome
  }

  /**
   * Reader thread: decodes and dispatches companion events until EOF/error marks the connection
   * dropped. Undecodable lines are skipped (still teed) so an unknown event can't kill the session.
   */
  private fun readLoop(reader: BufferedReader) {
    try {
      while (true) {
        val line = reader.readLine() ?: break
        tee?.record(ProtocolTee.RECV, line)
        when (val event = CompanionWire.decode(line)) {
          is CompanionEvent.Ready -> serverReady = true
          is CompanionEvent.SaveComplete -> saveCompletions.put(Unit)
          is CompanionEvent.Report -> reports.put(event.report)
          is CompanionEvent.InstantReport -> instantReports.put(event.report)
          is CompanionEvent.WorldOpReport -> worldReports.put(event.report)
          // LoadProgress is a streamed stage with no consumer yet; a
          // Welcome outside the handshake and an unknown line are likewise ignored.
          is CompanionEvent.LoadProgress,
          is CompanionEvent.Welcome,
          null -> {}
        }
      }
    } catch (_: IOException) {
      // Fall through to the disconnect mark.
    } finally {
      connected = false
      // Release the fd promptly on EOF/crash instead of leaving it in CLOSE_WAIT until the
      // caller closes it. close() is idempotent, so the later close is harmless.
      synchronized(lock) {
        try {
          socket?.close()
        } catch (_: IOException) {}
      }
    }
  }

  /** Sends one raw line, best-effort. A send failure marks the connection dropped. */
  private fun send(rawLine: String): Boolean {
    synchronized(lock) {
      val out = writer ?: return false
      if (!connected) return false
      return try {
        out.write(rawLine)
        out.write("\n")
        out.flush()
        tee?.record(ProtocolTee.SEND, rawLine)
        true
      } catch (_: IOException) {
        connected = false
        false
      }
    }
  }

  override fun sendStatus(state: String, duration: String?, message: String?): Boolean =
      send(CompanionWire.encodeStatus(state, duration, message))

  fun sendLoadRequest(request: LoadRequest): Boolean = send(CompanionWire.encodeLoad(request))

  override fun sendInstantSwap(request: InstantSwapRequest): Boolean =
      send(CompanionWire.encodeInstantSwap(request))

  fun sendWorldRefresh(request: WorldRefreshRequest): Boolean =
      send(CompanionWire.encodeWorldRefresh(request))

  fun sendWorldWarmup(request: WorldWarmupRequest): Boolean =
      send(CompanionWire.encodeWorldWarmup(request))

  /**
   * Waits for the explicit server-readiness event. Readiness already streamed (or snapshotted in
   * the welcome) resolves immediately; the readiness check runs before the liveness checks so a
   * ready-then-crashed server still reports the readiness that genuinely happened.
   */
  fun awaitServerReady(timeoutMs: Long): Boolean {
    val deadline = System.currentTimeMillis() + timeoutMs
    while (true) {
      if (serverReady) return true
      if (!connected || !isAlive()) return false
      if (System.currentTimeMillis() >= deadline) return false
      Thread.sleep(AWAIT_POLL_INTERVAL_MS)
    }
  }

  /**
   * Drops any stale `saveComplete` still queued from an earlier save. Called before requesting a
   * new save so a late event from the previous cycle can't satisfy this one's wait.
   */
  fun drainSaveCompletions() {
    saveCompletions.clear()
  }

  /**
   * The one await loop, and with it the one place the drain-before-liveness invariant is written
   * down: an event that lands in the queue exactly as the process dies still wins, because losing
   * it would report a crash for work that genuinely completed. A dropped connection or dead process
   * short-circuits the wait rather than burning the whole timeout.
   *
   * [accept] maps a polled event to a terminal result, or null to keep waiting — which is how the
   * report awaits discard answers to a previous request whose id no longer matches.
   */
  private fun <E, R> await(
      queue: LinkedBlockingQueue<E>,
      timeoutMs: Long,
      onDisconnected: () -> R,
      onTimeout: () -> R,
      accept: (E) -> R?,
  ): R {
    val deadline = System.currentTimeMillis() + timeoutMs
    while (true) {
      val remaining = deadline - System.currentTimeMillis()
      val event = queue.poll(remaining.coerceIn(0, AWAIT_POLL_INTERVAL_MS), TimeUnit.MILLISECONDS)
      if (event != null) {
        accept(event)?.let {
          return it
        }
        continue
      }
      if (!connected || !isAlive()) return onDisconnected()
      if (remaining <= 0) return onTimeout()
    }
  }

  /** Waits for the companion's `saveComplete`; see [await] for the timing contract. */
  fun awaitSaveComplete(timeoutMs: Long): Boolean =
      await(
          saveCompletions,
          timeoutMs,
          onDisconnected = { false },
          onTimeout = { false },
          accept = { true },
      )

  /**
   * Waits for the companion's [LoadReport] answering [expectedRequestId]. Reports for other request
   * ids are stale answers to an earlier request — dropped, and the wait continues.
   */
  fun awaitReport(
      expectedRequestId: String,
      timeoutMs: Long,
  ): LoadWaitResult =
      await(
          reports,
          timeoutMs,
          onDisconnected = { LoadWaitResult.ServerExited },
          onTimeout = { LoadWaitResult.TimedOut },
          accept = { it.takeIf { r -> r.requestId == expectedRequestId }?.toWaitResult() },
      )

  /**
   * Waits for the [InstantSwapReport] answering [expectedRequestId]; same contract as
   * [awaitReport].
   */
  override fun awaitInstantReport(
      expectedRequestId: String,
      timeoutMs: Long,
  ): InstantWaitResult =
      await(
          instantReports,
          timeoutMs,
          onDisconnected = { InstantWaitResult.ServerExited },
          onTimeout = { InstantWaitResult.TimedOut },
          accept = {
            it.takeIf { r -> r.requestId == expectedRequestId }?.let(InstantWaitResult::Answered)
          },
      )

  /** Waits for the [WorldReport] answering [expectedRequestId]; same contract as [awaitReport]. */
  fun awaitWorldReport(
      expectedRequestId: String,
      timeoutMs: Long,
  ): WorldWaitResult =
      await(
          worldReports,
          timeoutMs,
          onDisconnected = { WorldWaitResult.ServerExited },
          onTimeout = { WorldWaitResult.TimedOut },
          accept = {
            it.takeIf { r -> r.requestId == expectedRequestId }?.let(WorldWaitResult::Answered)
          },
      )

  private fun LoadReport.toWaitResult(): LoadWaitResult =
      if (status == LoadStatus.OK) LoadWaitResult.Ok(this)
      else LoadWaitResult.Failed(message ?: "plugin load failed", this)

  override fun close() {
    synchronized(lock) {
      connected = false
      try {
        socket?.close()
      } catch (_: IOException) {}
      socket = null
      writer = null
    }
    readerThread?.join(READER_JOIN_TIMEOUT_MS)
    readerThread = null
  }
}
