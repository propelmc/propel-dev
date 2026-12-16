package dev.propelmc.cli.ipc

import dev.propelmc.cli.instant.CompanionLink
import dev.propelmc.cli.instant.RedefineCapability
import dev.propelmc.cli.sync.SyncPaths
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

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
    private const val PUSH_WATCH_POLL_MS = 50L
    private const val READER_JOIN_TIMEOUT_MS = 500L

    /** How long the next chunk of a delta may take. The companion has it ready on disk. */
    private const val CHUNK_TIMEOUT_MS = 30_000
    private val NOTHING = ByteArray(0)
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
  private val socketRef = AtomicReference<Socket?>()
  private var writer: OutputStream? = null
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

  /** The plugins that the developer's builds on, whose data this server takes and gives back. */
  @Volatile
  var dependencies: List<String> = emptyList()
    private set

  private val saveCompletions = LinkedBlockingQueue<Unit>()
  private val reports = LinkedBlockingQueue<LoadReport>()
  private val instantReports = LinkedBlockingQueue<InstantSwapReport>()
  private val worldReports = LinkedBlockingQueue<WorldReport>()
  private val pushReports = LinkedBlockingQueue<FilesPushed>()
  private val installReports = LinkedBlockingQueue<PluginsInstalled>()
  @Volatile private var pull: PendingPull<*>? = null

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
      val out = candidate.getOutputStream()
      val reader = FrameReader(candidate.getInputStream(), CompanionWire::parse)
      val welcome = performHandshake(target, out, reader)
      candidate.soTimeout = 0
      if (welcome.serverReady) serverReady = true
      synchronized(lock) {
        socketRef.set(candidate)
        writer = out
        // Publish the capability BEFORE flipping `connected`: every reader gates on isConnected,
        // so setting it afterwards leaves a window where another thread sees a live connection
        // whose capability still reads NONE.
        capability = welcome.capability
        dependencies = welcome.dependencies
        connected = true
      }
      readerThread =
          Thread({ readLoop(candidate, reader) }, "companion-ipc-reader").apply {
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
      out: OutputStream,
      reader: FrameReader,
  ): CompanionEvent.Welcome {
    val hello = CompanionWire.encodeHello(target.token)
    out.write("$hello\n".toByteArray())
    tee?.record(ProtocolTee.SEND, CompanionWire.encodeHello(ProtocolTee.HIDDEN_TOKEN))
    val line = reader.read()?.line ?: throw IOException("companion closed during handshake")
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
  private fun readLoop(connection: Socket, reader: FrameReader) {
    try {
      while (true) dispatch(connection, reader, nextFrame(reader) ?: break)
    } catch (_: IOException) {
      // Fall through to the disconnect mark.
    } finally {
      connected = false
      pull?.connectionDropped()
      // Release the fd promptly on EOF/crash instead of leaving it in CLOSE_WAIT until the
      // caller closes it. Closed outside `lock` so a blocked write never stalls cleanup.
      closeSocketNow()
    }
  }

  private fun nextFrame(reader: FrameReader): Frame? =
      reader.read()?.also { tee?.record(ProtocolTee.RECV, it.line) }

  private fun dispatch(connection: Socket, reader: FrameReader, frame: Frame) {
    when (val event = frame.message?.let(CompanionWire::decode)) {
      is CompanionEvent.Ready -> serverReady = true
      is CompanionEvent.SaveComplete -> saveCompletions.put(Unit)
      is CompanionEvent.Report -> reports.put(event.report)
      is CompanionEvent.InstantReport -> instantReports.put(event.report)
      is CompanionEvent.WorldOpReport -> worldReports.put(event.report)
      is CompanionEvent.PushReport -> pushReports.put(event.report)
      is CompanionEvent.InstallReport -> installReports.put(event.report)
      is CompanionEvent.Delta -> receiveDelta(connection, reader, event.header)
      // LoadProgress is a streamed stage with no consumer yet; a
      // Welcome outside the handshake and an unknown line are likewise ignored.
      is CompanionEvent.LoadProgress,
      is CompanionEvent.Welcome,
      null -> {}
    }
  }

  /** Sends one raw line, best-effort. A send failure marks the connection dropped. */
  private fun send(rawLine: String): Boolean = send(rawLine, NOTHING, 0)

  private fun send(rawLine: String, payload: ByteArray, length: Int): Boolean {
    synchronized(lock) {
      val out = writer ?: return false
      if (!connected) return false
      return try {
        out.write("$rawLine\n".toByteArray())
        if (length > 0) out.write(payload, 0, length)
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

  /** Lets the players in who wait for this build. Sent once the plugin runs. */
  fun sendDeployComplete(): Boolean = send(CompanionWire.encodeDeployComplete())

  /** Turns the players away who wait for this build. */
  fun sendDeployFailed(): Boolean = send(CompanionWire.encodeDeployFailed())

  // ── Files ───────────────────────────────────────────────────────────

  /**
   * Sends the bundle that [write] writes and waits until the companion has put its files in place.
   * An exception of [write]'s own is passed on, and the companion drops what it has got so far.
   */
  fun pushFiles(
      request: PushFilesRequest,
      timeoutMs: Long,
      write: (OutputStream) -> Unit,
  ): TransferResult<FilesPushed> =
      sendBundle(
          CompanionWire.encodePushFiles(request),
          request.requestId,
          timeoutMs,
          write,
          pushReports,
      ) { report ->
        report
            .takeIf { it.requestId == request.requestId }
            ?.let {
              TransferResult.of(it, it.status, it.message ?: "the server could not take the files")
            }
      }

  /**
   * As [pushFiles], for a bundle of plugins. Once it is there, the server may keep the data of
   * other [dependencies] than it said before.
   */
  fun installPlugins(
      request: InstallPluginsRequest,
      timeoutMs: Long,
      write: (OutputStream) -> Unit,
  ): TransferResult<PluginsInstalled> {
    val result =
        sendBundle(
            CompanionWire.encodeInstallPlugins(request),
            request.requestId,
            timeoutMs,
            write,
            installReports,
        ) { report ->
          report
              .takeIf { it.requestId == request.requestId }
              ?.let {
                TransferResult.of(
                    it,
                    it.status,
                    it.message ?: "the server could not take the plugins",
                )
              }
        }
    if (result is TransferResult.Ok) {
      dependencies = result.value.dependencies.filter(SyncPaths::isName)
    }
    return result
  }

  /** Sends [header] and a bundle after it, then waits for what [accept] takes as the answer. */
  private fun <T> sendBundle(
      header: String,
      requestId: String,
      timeoutMs: Long,
      write: (OutputStream) -> Unit,
      answers: LinkedBlockingQueue<T>,
      accept: (T) -> TransferResult<T>?,
  ): TransferResult<T> {
    val deadline = System.currentTimeMillis() + timeoutMs
    val aborted = AtomicReference<TransferResult<Nothing>?>()
    val sent =
        sendWithDeadline(deadline, aborted) {
          if (!send(header)) return@sendWithDeadline false
          Chunks.send(requestId, ::send, write)
          true
        }
    aborted.get()?.let {
      return it
    }
    if (!sent) return TransferResult.ServerExited
    val remaining = (deadline - System.currentTimeMillis()).coerceAtLeast(0L)
    return await(
        answers,
        remaining,
        onDisconnected = { TransferResult.ServerExited },
        onTimeout = { TransferResult.TimedOut },
        accept = accept,
    )
  }

  private fun sendWithDeadline(
      deadline: Long,
      aborted: AtomicReference<TransferResult<Nothing>?>,
      block: () -> Boolean,
  ): Boolean {
    val finished = CountDownLatch(1)
    val watcher =
        Thread(
                {
                  while (!finished.await(PUSH_WATCH_POLL_MS, TimeUnit.MILLISECONDS)) {
                    val outcome =
                        when {
                          !isAlive() -> TransferResult.ServerExited
                          System.currentTimeMillis() >= deadline -> TransferResult.TimedOut
                          else -> continue
                        }
                    if (aborted.compareAndSet(null, outcome)) {
                      connected = false
                      closeSocketNow()
                    }
                    return@Thread
                  }
                },
                "companion-ipc-push-watchdog",
            )
            .apply {
              isDaemon = true
              start()
            }
    return try {
      block()
    } catch (e: IOException) {
      if (aborted.get() == null && connected) throw e
      false
    } finally {
      finished.countDown()
      watcher.join(PUSH_WATCH_POLL_MS * 2)
    }
  }

  private fun closeSocketNow() {
    try {
      socketRef.getAndSet(null)?.close()
    } catch (_: IOException) {}
  }

  /**
   * Asks for what has changed on the server and hands the bundle to [receive], which runs on the
   * reader thread. [timeoutMs] is for the companion to save and compare; from then on the bundle
   * may take as long as it keeps coming.
   */
  fun <T> pullDelta(
      request: PullDeltaRequest,
      timeoutMs: Long,
      receive: (FilesDelta, InputStream) -> T,
  ): TransferResult<T> {
    val pending = PendingPull(request.requestId, receive)
    pull = pending
    try {
      if (!send(CompanionWire.encodePullDelta(request))) return TransferResult.ServerExited
      // The reader may have ended before it could see this pull.
      if (!connected) pending.connectionDropped()
      return pending.await(timeoutMs, isAlive)
    } finally {
      pull = null
    }
  }

  /** Runs on the reader thread. Also reads past a delta that nobody waits for any more. */
  private fun receiveDelta(connection: Socket, reader: FrameReader, header: FilesDelta) {
    val pending = pull?.takeIf { it.requestId == header.requestId }
    if (header.status != TransferStatus.OK) {
      pending?.refused(header.message ?: "the server could not send its files")
      return
    }
    val chunks =
        ChunkInputStream(
            header.requestId,
            next = { nextFrame(reader) },
            other = { dispatch(connection, reader, it) },
        )
    connection.soTimeout = CHUNK_TIMEOUT_MS
    pending?.receive(header, chunks)
    chunks.drain()
    connection.soTimeout = 0
    pending?.finish()
  }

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
    // Close the socket outside `lock` first so any thread blocked in a socket write unblocks
    // immediately instead of deadlocking shutdown (e.g. Ctrl-C against a frozen VM).
    connected = false
    closeSocketNow()
    synchronized(lock) { writer = null }
    readerThread?.join(READER_JOIN_TIMEOUT_MS)
    readerThread = null
  }
}
