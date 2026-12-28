package dev.propelmc.cli.session

import dev.propelmc.cli.sync.StateSync
import dev.propelmc.cli.util.TimeLimit
import java.io.IOException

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

  /** Until the next copy, since the last one began, or the server. */
  private var pause = TimeLimit(limits.copyEveryMs)

  /** [server] has just got its state. */
  fun started() {
    pause = TimeLimit(limits.copyEveryMs)
  }

  /** Begins a copy of [server] if it is time for one, and does not wait for it. */
  fun beginIfDue(server: DevServer) {
    if (thread?.isAlive == true || !pause.isOver) return
    val state = server.state?.takeIf { server.isPluginRunning } ?: return
    val companion = server.companion ?: return
    started()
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

  /**
   * Ends the copy that is being made, if there is one. One that is arriving is put in place. An
   * interrupt leaves it to the next call to wait for that: the end of the session comes here too.
   */
  fun stop() {
    val current = thread ?: return
    current.interrupt()
    current.join()
    thread = null
  }

  private companion object {
    const val NAME = "propel-dev-running-copy"
  }
}
