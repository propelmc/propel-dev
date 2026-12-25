package dev.propelmc.cli.session

import dev.propelmc.cli.propel.Instance
import dev.propelmc.cli.server.BaseSnapshot
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicReference

/**
 * A server that starts while Gradle still compiles, for the [plan] that the last build suggests.
 * [look] looks for its snapshot, and [spawn] restores a server from that. Both run on a thread of
 * their own, so neither may print anything or change what the session's thread goes by.
 *
 * It is a guess, and nobody hears of one that came to nothing: the session then does the same in
 * its own time, and says what is wrong.
 */
internal class EarlyStart(
    val plan: Plan,
    private val look: () -> Found?,
    private val spawn: (Found) -> Instance,
) {
  /** The [base] for [plan]. The [digest] is another one when any file in it is. */
  class Found(val digest: String, val base: BaseSnapshot)

  private enum class Stage {
    LOOKING,
    SPAWNING,
    CANCELLED,
  }

  private val stage = AtomicReference(Stage.LOOKING)
  private val found = CompletableFuture<Found?>()
  private val server = CompletableFuture<Instance?>()
  private val thread =
      Thread(::run, "early-start").apply {
        isDaemon = true
        // Java would print even an error, right into what the session draws.
        setUncaughtExceptionHandler { _, _ -> }
      }

  fun begin() = also { thread.start() }

  private fun run() {
    try {
      val result = look()
      found.complete(result)
      if (result == null || !stage.compareAndSet(Stage.LOOKING, Stage.SPAWNING)) return
      server.complete(spawn(result))
    } catch (
        @Suppress("TooGenericExceptionCaught", "SwallowedException") // See above.
        _: Exception) {
      // Those who wait are answered below.
    } finally {
      found.complete(null)
      server.complete(null)
    }
  }

  /** Waits until it is known whether there is a snapshot to start from. */
  fun found(): Found? = found.get()

  /** Waits for the server. Null when it did not start, though one may have been left behind. */
  fun server(): Instance? = server.get()

  /**
   * Breaks it off, and returns once nothing more comes of it. Then says whether there may be a
   * server, which is the caller's to end: the call that starts one may have been through.
   */
  fun cancel(): Boolean {
    stage.compareAndSet(Stage.LOOKING, Stage.CANCELLED)
    thread.interrupt()
    // Every call to Propel ends at once then. What else may take long does not start a server.
    thread.join(CANCEL_MS)
    return stage.get() == Stage.SPAWNING
  }

  companion object {
    private const val SWITCH = "PROPEL_DEV_PARALLEL_START"
    private const val CANCEL_MS = 2_000L

    /** Whether the user has it, which is so unless they say no. */
    fun isWanted(environment: (String) -> String?) = environment(SWITCH) != "0"
  }
}
