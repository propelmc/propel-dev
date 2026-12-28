package dev.propelmc.cli.session

import dev.propelmc.cli.sync.StateSync
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Copies the state out of the running server every now and then, so that little is lost if the
 * server is lost, with the machine or with Propel's runtime. The next session starts from that. It
 * has what a normal server would have on its disk after the same, and like there nobody notices.
 *
 * Works on a thread of its own, but never beside a round: whoever else uses the state calls [stop]
 * first. All of this is for the session's thread.
 */
internal class RunningCopier(private val limits: SessionLimits) {
  private var thread: Thread? = null

  /** When the last copy began, or the server, by [System.nanoTime]. */
  private var last = 0L

  /** [server] has just got its state. */
  fun started() {
    last = System.nanoTime()
  }

  /** Begins a copy of [server] if it is time for one, and does not wait for it. */
  fun beginIfDue(server: DevServer) {
    if (thread?.isAlive == true) return
    if (TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - last) < limits.copyEveryMs) return
    val state = server.state?.takeIf { server.isPluginRunning } ?: return
    val companion = server.companion ?: return
    last = System.nanoTime()
    thread =
        Thread(
                {
                  copy(
                      StateSync(state.store, companion, limits.saveMs),
                      state,
                      companion.dependencies,
                  )
                },
                NAME,
            )
            .apply {
              isDaemon = true
              start()
            }
  }

  private fun copy(sync: StateSync, state: DevState, dependencies: Collection<String>) {
    try {
      sync.copy(state.scopeWith(dependencies))
    } catch (_: IOException) {
      // The next copy or the next reload has all of it, and only the latter has to say why not.
    } catch (_: InterruptedException) {
      // By stop().
    }
  }

  /** Ends the copy that is being made, if there is one. One that is arriving is put in place. */
  fun stop() {
    val current = thread ?: return
    thread = null
    current.interrupt()
    current.join()
  }

  private companion object {
    const val NAME = "propel-dev-running-copy"
  }
}
