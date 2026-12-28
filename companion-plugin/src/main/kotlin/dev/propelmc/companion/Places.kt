package dev.propelmc.companion

import dev.propelmc.companion.sync.Delta
import dev.propelmc.companion.sync.Found
import dev.propelmc.companion.sync.SyncPaths
import dev.propelmc.companion.sync.messageOf
import java.io.File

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

/** Finishes this one and its bundle, of which the roots [covered] are complete. */
internal fun Delta.answer(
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
