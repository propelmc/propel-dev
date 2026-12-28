package dev.propelmc.companion

import dev.propelmc.companion.host.FreeMemory
import dev.propelmc.companion.sync.BundleWriter
import dev.propelmc.companion.sync.Delta
import dev.propelmc.companion.sync.SteadyCopy
import java.io.File
import java.nio.file.Files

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

  private val copy = SteadyCopy(room = ::room)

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
        delta.answer(request, places.covered - busy, start)
      }

  /**
   * What the copies of a root may take. They are in the VM's memory, as all files of the server
   * are, and are there twice as they get into the bundle. Whoever plays there needs the rest.
   */
  private fun room(): Long {
    val onDisk = Files.getFileStore(state.toPath()).usableSpace
    val inMemory = FreeMemory.mib()?.let { it * BYTES_IN_MIB } ?: onDisk
    return minOf(onDisk, inMemory) / SHARE
  }

  private companion object {
    const val BYTES_IN_MIB = 1L shl 20
    const val SHARE = 4
    const val GIVEN_UP = "nobody waits for this copy any more"
  }
}
