package dev.propelmc.companion

import dev.propelmc.companion.sync.BundleWriter
import dev.propelmc.companion.sync.Delta
import dev.propelmc.companion.sync.Found
import dev.propelmc.companion.sync.RunningCopy
import dev.propelmc.companion.sync.SyncPaths
import dev.propelmc.companion.sync.messageOf
import java.io.File
import java.nio.file.Files

/** Where all is that a pull gives to the CLI, by logical path. */
internal class Places(
    private val directories: Map<String, File>,
    private val mayBeLinks: Set<String>,
    /** What is made for the pull, and not a file that is copied. */
    val contents: Map<String, ByteArray>,
    /** The roots that this server gives back. */
    val covered: Set<String>,
) {
  /** Those of the [directories]. */
  val roots = directories.keys.map(SyncPaths::rootOf).distinct()

  /** What there is of [root] now. */
  fun find(root: String) =
      Found().apply {
        for ((path, place) in directories) {
          if (SyncPaths.rootOf(path) != root) continue
          if (path in mayBeLinks) add(path, place.toPath()) else addTree(path, place.toPath())
        }
      }
}

/**
 * Copies the state out of a server that goes on, on a [background] thread. The CLI asks for it
 * every now and then, so that little is lost if this server is lost with its machine.
 */
internal class RunningCopies(
    private val state: File,
    private val ipc: CompanionIpc,
    private val background: (() -> Unit) -> Unit,
) {
  /** The request that a copy is being made for. */
  @Volatile private var current: String? = null

  private val copy = RunningCopy()

  /** Has the one that is being made end early: nobody waits for it any more. */
  fun stop() {
    current = null
  }

  private fun isWanted(request: HostPullDeltaRequest) = current == request.requestId

  /** Copies for [request] what [locate] says, which is asked now. Main thread only. */
  fun begin(request: HostPullDeltaRequest, locate: () -> Places) {
    val start = System.currentTimeMillis()
    current = request.requestId
    val places =
        try {
          locate()
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) { // The CLI is to know.
          ipc.sendFilesDelta(request.failed(start, e), null)
          return
        }
    background {
      val directory = File(state, "copy-${System.nanoTime()}")
      val spool = File(directory, "bundle")
      val header =
          try {
            Files.createDirectories(directory.toPath())
            take(request, places, spool, start).also { check(isWanted(request)) { GIVEN_UP } }
          } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            request.failed(start, e)
          }
      try {
        ipc.sendAndDelete(header, spool)
      } finally {
        directory.deleteRecursively()
      }
    }
  }

  @Synchronized
  private fun take(
      request: HostPullDeltaRequest,
      places: Places,
      spool: File,
      start: Long,
  ): HostFilesDelta =
      spool.outputStream().buffered().use { out ->
        val delta = Delta(request.manifest, BundleWriter(out))
        val busy = mutableSetOf<String>()
        for (root in places.roots) {
          val directory = File(spool.parentFile, "root")
          val files =
              copy.take(request.manifest, directory, { check(isWanted(request)) { GIVEN_UP } }) {
                places.find(root)
              }
          if (files == null) busy += root else files.forEach(delta::addCopy)
          directory.deleteRecursively()
        }
        places.contents.forEach(delta::add)
        delta.finish(request, places.covered - busy, start)
      }

  private companion object {
    const val GIVEN_UP = "nobody waits for this copy any more"
  }
}

/** Finishes this one and its bundle, of which the roots [covered] are complete. */
internal fun Delta.finish(
    request: HostPullDeltaRequest,
    covered: Set<String>,
    start: Long,
): HostFilesDelta {
  val deleted = finish(covered)
  return HostFilesDelta(
      requestId = request.requestId,
      status = HostTransferStatus.OK,
      changed = changed,
      deleted = deleted,
      durationMs = System.currentTimeMillis() - start,
      skipped = skipped,
  )
}

internal fun HostPullDeltaRequest.failed(start: Long, e: Exception) =
    HostFilesDelta(
        requestId = requestId,
        status = HostTransferStatus.FAILED,
        durationMs = System.currentTimeMillis() - start,
        message = messageOf(e),
    )

/** Sends [bundle] after [header] unless that says that it failed. */
internal fun CompanionIpc.sendAndDelete(header: HostFilesDelta, bundle: File) {
  try {
    val isOk = header.status == HostTransferStatus.OK
    sendFilesDelta(header, bundle.takeIf { isOk && it.exists() })
  } finally {
    bundle.delete()
  }
}
