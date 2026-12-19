package dev.propelmc.cli.session

import dev.propelmc.cli.propel.ExecRequest
import dev.propelmc.cli.propel.ExecResult
import dev.propelmc.cli.propel.PropelApiException
import dev.propelmc.cli.propel.PropelClient
import java.io.File
import java.util.concurrent.TimeUnit

/** There is no server that a command could go to. What its [reason] says is for the user. */
internal class NoServerException(val reason: Reason) : Exception(reason.message) {
  enum class Reason(val message: String, val hint: String) {
    NO_SESSION("No 'propel dev' is running in this project", "Start one there with 'propel dev'"),

    /** It is from before there was a [SessionRecord], or could not write one. */
    SILENT_SESSION(
        "The 'propel dev' of this project does not say which server it has",
        "Stop it and start it again",
    ),
    CRASHED("The server stopped unexpectedly", "The next save starts a new one"),

    /** The last round came to nothing, and the session waits for a change. */
    NO_SERVER(
        "The plugin is not running on any server",
        "'propel dev' says why, and starts one with the next save",
    ),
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
  /**
   * Has the console run a line once the plugin runs: first the session gets to finish what it is
   * at, however long that takes. If the server is replaced before the command is done, the next one
   * gets it as well, as nothing of what it did or printed there is certain to have been carried
   * over.
   */
  fun exec(request: ExecRequest): ExecResult {
    await() // Nobody wakes Propel for a server that is not there.
    connect().use { client ->
      var server = await() // That may have taken a while.
      while (true) {
        val began = System.nanoTime()
        try {
          return client.exec(server, request)
        } catch (e: PropelApiException) {
          if (e.code == PropelApiException.INVALID_ARGUMENT) throw e
          // Only a server that was waited for to the last is certain to be there still. Propel also
          // says that nothing matched when the log ended without it.
          val took = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - began)
          val isThere = e.code == PropelApiException.EXPECT_NOT_MATCHED && took >= request.timeoutMs
          if (!isThere) awaitNews(server)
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
      if (!session.working) return session.server ?: throw NoServerException(whyNone(session))
      Thread.sleep(LOOK_MS)
    }
  }

  private fun whyNone(session: SessionRecord) =
      if (session.crashed) NoServerException.Reason.CRASHED else NoServerException.Reason.NO_SERVER

  /** A session takes a moment to notice that its [server] is gone. */
  private fun awaitNews(server: String) {
    val deadline = deadline()
    while (System.nanoTime() < deadline) {
      val session = session()
      if (session.working || session.server != server) return
      Thread.sleep(LOOK_MS)
    }
  }

  /** What the session says. It may have only just begun, or be about to say something else. */
  private fun session(): SessionRecord {
    val deadline = deadline()
    while (SessionLock.isHeld(projectDir)) {
      SessionRecord.read(projectDir)?.let {
        return it
      }
      if (System.nanoTime() >= deadline) {
        throw NoServerException(NoServerException.Reason.SILENT_SESSION)
      }
      Thread.sleep(LOOK_MS)
    }
    throw NoServerException(NoServerException.Reason.NO_SESSION)
  }

  private fun deadline() = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(NEWS_MS)

  private companion object {
    const val LOOK_MS = 50L

    /** The session looks that often, and may have to ask Propel then. */
    val NEWS_MS = SessionLimits().watchMs + 2_500L
  }
}
