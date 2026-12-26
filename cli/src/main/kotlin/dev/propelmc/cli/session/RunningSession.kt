package dev.propelmc.cli.session

import dev.propelmc.cli.config.HumanDuration
import dev.propelmc.cli.propel.PropelApiException
import dev.propelmc.cli.util.Platform
import dev.propelmc.cli.util.TimeLimit
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * There is no session, or what it has is not what was asked for. [problem] is for the user, and
 * [hint] says what to do.
 */
internal class NoServerException(
    val problem: RoundProblem,
    val hint: String,
    /** What the session says while it is still working. */
    val session: SessionRecord? = null,
    /** There is none, and no word of what became of the last one. Another one can be started. */
    val isNone: Boolean = false,
) : Exception(problem.message) {
  companion object {
    /** What to do when a session in the background has ended before it was ready. */
    const val START_AGAIN = "Nothing runs in the background now. Put that right and start it again"

    /** [last] is what the last one has left behind. */
    fun noSession(last: SessionRecord?): NoServerException {
      last?.startProblem?.let {
        val message = "The last 'propel dev --detach' did not get ready: ${it.message}"
        val lines = it.lines + listOfNotNull(last.problem?.message)
        return NoServerException(it.copy(message = message, lines = lines), START_AGAIN)
      }
      val problem = "No 'propel dev' is running in this project"
      return NoServerException(
          RoundProblem(PropelApiException.NOT_FOUND, problem),
          "Start one there with 'propel dev'",
          isNone = true,
      )
    }

    /** It is suspended, or stuck, or cannot write its [SessionRecord], or is of another version. */
    fun silentSession(pid: Long?): NoServerException {
      val kill = if (Platform.isWindows) "taskkill /F /PID" else "kill -9"
      return NoServerException(
          RoundProblem(
              PropelApiException.NOT_FOUND,
              "The 'propel dev' of this project does not answer",
          ),
          "Go on with it if it is suspended, or " +
              if (pid == null) "stop it and start it again" else "end it with '$kill $pid'",
      )
    }

    fun stillWorking(session: SessionRecord, limit: TimeLimit) =
        NoServerException(
            RoundProblem(
                PropelApiException.TIMEOUT,
                "Still working after ${HumanDuration(limit.ms ?: 0)}" +
                    session.doing?.let { ": $it" }.orEmpty(),
            ),
            "It goes on. 'propel dev status --wait' waits for it again, 'propel dev logs -f' shows it",
            session,
        )
  }
}

/** The session that runs in [projectDir], for another process than the session's. */
internal class RunningSession(
    private val projectDir: File,
    /** For the session to answer, which takes it no longer than a look at the files. */
    private val answerMs: Long = LookRequests.ANSWER_MS,
) {
  /** What the session says once it has looked for changes that nobody has told it of. */
  fun now(): SessionRecord = ofSession {
    if (hasLooked(it)) SessionRecord.read(projectDir) else null
  }

  /** The same once it is done with all that it found, or is still at it when [limit] is over. */
  fun atRest(limit: TimeLimit = TimeLimit()): SessionRecord {
    while (true) {
      val session = now()
      if (!session.working || limit.isOver) return session
      // The next look tells what was saved meanwhile, and that the session is still alive.
      until(minOf(WORK_MS, limit.leftMs)) { !lastSaid().working }
    }
  }

  /**
   * The session at rest, on a server with all that was saved before. Throws if it has none, or none
   * within [limit].
   */
  fun ready(limit: TimeLimit = TimeLimit()): SessionRecord = onServer(atRest(limit), limit)

  private fun onServer(session: SessionRecord, limit: TimeLimit): SessionRecord {
    if (session.working) throw NoServerException.stillWorking(session, limit)
    throw NoServerException(session.trouble ?: return session, session.whatIsLeft())
  }

  /**
   * Has it take a fresh server, and returns once that is [ready]. If this is broken off before, the
   * session goes on without starting anything over. It does that when [limit] is over, as whoever
   * has set one was told so.
   */
  fun reload(
      how: SessionRequest = SessionRequest.RELOAD,
      limit: TimeLimit = TimeLimit(),
  ): SessionRecord {
    requireSession()
    how.leave(projectDir).use { request ->
      ask(request)
      val session = atRest(limit)
      if (session.working) request.leaveToSession()
      return onServer(session, limit)
    }
  }

  /** What a [stop] has come to. */
  class End(
      /** Whether that has ended it. False when there was none, or none any more. */
      val isNew: Boolean,
      /** Why its world is not saved, or null when it is. */
      val lostWorld: RoundProblem? = null,
  )

  /** Ends it, and returns once it has ended. */
  fun stop(): End {
    val asked =
        try {
          requireSession()
          SessionRequest.STOP.leave(projectDir).use(::ask)
        } catch (e: NoServerException) {
          // It may just have ended by itself, or for somebody else.
          if (SessionLock.isHeld(projectDir)) throw e
          return End(isNew = false)
        }
    if (!until(END_MS) { !SessionLock.isHeld(projectDir) }) {
      throw NoServerException.silentSession(asked.pid)
    }
    // One whose world is saved leaves nothing, or only why it never was ready.
    val left = SessionRecord.read(projectDir)?.takeIf { it.pid == asked.pid }
    val wasKilled = left != null && left.problem == null && left.startProblem == null
    return End(isNew = true, if (wasKilled) RoundProblem.WORLD_LOST else left?.problem)
  }

  /** The session takes a moment to notice that its [server] is gone. */
  fun awaitNews(server: String) {
    until(NEWS_MS) { lastSaid().let { it.working || it.server != server } }
  }

  /** The session knows of it once this returns, which is what it said before. */
  private fun ask(request: SessionRequest.Left): SessionRecord {
    var asked: SessionRecord? = null
    try {
      return ofSession {
        asked = it
        // One of an older version looks as well, and leaves what it doesn't know.
        it.takeIf { hasLooked(it) && request.isTaken }
      }
    } catch (e: NoServerException) {
      // One that ends may be gone before it can answer.
      return asked?.takeIf { !request.takeBack() } ?: throw e
    }
  }

  private fun hasLooked(session: SessionRecord): Boolean =
      when (session.port?.let { LookRequests.ask(it, answerMs) }) {
        LookRequests.Answer.LOOKED -> true
        LookRequests.Answer.SILENCE -> throw NoServerException.silentSession(session.pid)
        else -> false
      }

  /** What the session says. It may have only just begun, or be about to say something else. */
  private fun lastSaid(): SessionRecord = ofSession { it }

  private fun ofSession(ask: (SessionRecord) -> SessionRecord?): SessionRecord {
    var answer: SessionRecord? = null
    until(NEWS_MS) {
      requireSession()
      answer = SessionRecord.read(projectDir)?.let(ask)
      answer != null
    }
    return answer ?: throw NoServerException.silentSession(SessionRecord.read(projectDir)?.pid)
  }

  private fun requireSession() {
    if (!SessionLock.isHeld(projectDir)) {
      throw NoServerException.noSession(SessionRecord.read(projectDir))
    }
  }

  /** Waits until [isDone], for [limitMs] at the most. False when it is not. */
  private fun until(limitMs: Long, isDone: () -> Boolean): Boolean {
    val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(limitMs)
    while (!isDone()) {
      if (System.nanoTime() >= deadline) return false
      Thread.sleep(LOOK_MS)
    }
    return true
  }

  private companion object {
    const val LOOK_MS = 50L
    const val WORK_MS = 5_000L
    val LIMITS = SessionLimits()

    /** The session looks that often, and may have to ask Propel then. */
    val NEWS_MS = LIMITS.watchMs + 2_500L

    /** What the session gives itself for that, and a moment more. */
    val END_MS = LIMITS.shutdownMs + LIMITS.lastKillMs + 5_000L
  }
}
