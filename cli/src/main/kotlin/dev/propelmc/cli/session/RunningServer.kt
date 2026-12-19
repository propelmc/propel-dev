package dev.propelmc.cli.session

import dev.propelmc.cli.propel.ExecRequest
import dev.propelmc.cli.propel.ExecResult
import dev.propelmc.cli.propel.PropelApiException
import dev.propelmc.cli.propel.PropelClient
import java.io.File

/** There is no server that a command could go to. The message and [hint] are for the user. */
internal class NoServerException(val reason: Reason, val hint: String) : Exception(reason.message) {
  enum class Reason(val message: String) {
    NO_SESSION("No 'propel dev' is running in this project"),
    SESSION_ENDED("The 'propel dev' of this project has ended"),

    /** The last round came to nothing, and the session waits for a change. */
    NO_SERVER("The plugin is not running on any server"),
  }
}

/**
 * The server of the session that runs in [projectDir], for another process than the session's. It
 * is another one after each full reload, and this follows it.
 */
internal class RunningServer(
    private val projectDir: File,
    private val connect: () -> PropelClient,
) {
  private var hasSeenSession = false

  /**
   * Has the console run a line once the plugin runs: first the session gets to finish what it is
   * at, however long that takes. If the server is replaced before the command is done, the next one
   * gets it as well, as nothing of what it did or printed there is certain to have been carried
   * over.
   */
  fun exec(request: ExecRequest): ExecResult {
    var server = await()
    connect().use { client ->
      while (true) {
        try {
          return client.exec(server, request)
        } catch (e: PropelApiException) {
          if (e.code == PropelApiException.INVALID_ARGUMENT) throw e
          // One that answered in time is still there, and so there is nothing to wait for.
          if (e.code != PropelApiException.EXPECT_NOT_MATCHED) awaitNews(server)
          val next = await()
          if (next == server) throw e
          server = next
        }
      }
    }
  }

  /** The id of the server once the session is done with what it is at. */
  private fun await(): String {
    while (true) {
      val session = session()
      if (!session.working) {
        return session.server ?: throw NoServerException(NoServerException.Reason.NO_SERVER, FIX)
      }
      Thread.sleep(LOOK_MS)
    }
  }

  /** A session takes a moment to notice that its [server] is gone. */
  private fun awaitNews(server: String) {
    val deadline = System.nanoTime() + NEWS_MS * NANOS_PER_MS
    while (System.nanoTime() < deadline) {
      val session = session()
      if (session.working || session.server != server) return
      Thread.sleep(LOOK_MS)
    }
  }

  private fun session(): SessionRecord {
    val session = SessionRecord.read(projectDir)
    if (session != null) return session.also { hasSeenSession = true }
    throw if (hasSeenSession) NoServerException(NoServerException.Reason.SESSION_ENDED, START)
    else NoServerException(NoServerException.Reason.NO_SESSION, START)
  }

  private companion object {
    const val LOOK_MS = 50L
    const val NANOS_PER_MS = 1_000_000L

    /** Longer than [SessionLimits.watchMs], with time to look at the server. */
    const val NEWS_MS = 3_000L
    const val START = "Start one there with 'propel dev'"
    const val FIX = "The session says why, and starts one with the next change"
  }
}
