package dev.propelmc.cli.session

import dev.propelmc.cli.config.HumanDuration
import dev.propelmc.cli.propel.PropelApiException
import dev.propelmc.cli.util.Platform
import dev.propelmc.cli.util.ProcessIds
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
  /**
   * For whoever wants [what] to start over: the session has taken that on, and then it was gone or
   * suspended.
   */
  fun unsureOf(what: String) =
      NoServerException(problem, "$hint. Whether the $what was started over is not known")

  companion object {
    /** What to do when a session in the background has ended before it was ready. */
    const val START_AGAIN = "Nothing runs in the background now. Put that right and start it again"

    fun noSession(projectDir: File): NoServerException {
      val last = SessionRecord.read(projectDir)
      last?.startProblem?.let {
        val message = "The last 'propel dev --detach' did not get ready: ${it.message}"
        val lines = it.lines + listOfNotNull(last.problem?.message)
        return NoServerException(it.copy(message = message, lines = lines), START_AGAIN)
      }
      val problem = "No 'propel dev' is running in this project"
      return NoServerException(
          RoundProblem(PropelApiException.NOT_FOUND, problem),
          if (UnsavedServer.isThere(projectDir))
              "The last one was killed. 'propel dev' goes on with its server, as long as that runs"
          else "Start one there with 'propel dev'",
          isNone = true,
      )
    }

    /** The one that was asked is gone, and the one that runs now has not heard of that. */
    fun anotherOne() =
        NoServerException(
            RoundProblem(PropelApiException.NOT_FOUND, "The session that was asked has ended"),
            "Another one runs here now: ask that one",
        )

    /**
     * It is suspended, or stuck, or cannot write its [SessionRecord], or is of another version. Or
     * it runs where nobody gets from here, and there its process id is somebody else's.
     */
    fun silentSession(last: SessionRecord?, limit: TimeLimit = TimeLimit()): NoServerException {
      val who = "The 'propel dev' of this project"
      val problem =
          if (!limit.isOver) RoundProblem(PropelApiException.NOT_FOUND, "$who does not answer")
          else {
            val within = HumanDuration(limit.ms ?: 0)
            RoundProblem(PropelApiException.TIMEOUT, "$who did not answer within $within")
          }
      val then = "The next 'propel dev' goes on with its server then, as long as that runs"
      val hint =
          if (last != null && ProcessIds.isHere(last.pid, last.pidSince)) {
            val kill = if (Platform.isWindows) "taskkill /F /PID" else "kill -9"
            "Go on with it if it is suspended, or end it with '$kill ${last.pid}'. $then"
          } else {
            "It may be suspended, or run in a container or on another machine. " +
                "Go on with it there, or kill it. $then"
          }
      return NoServerException(problem, hint)
    }

    /** Null when [session] is ready. [limit] is over when it is still working. */
    fun notReady(session: SessionRecord, limit: TimeLimit): NoServerException? =
        if (session.working) stillWorking(session, limit)
        else session.trouble?.let { NoServerException(it, session.whatIsLeft()) }

    private fun stillWorking(session: SessionRecord, limit: TimeLimit) =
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
  fun now(limit: TimeLimit = TimeLimit()): SessionRecord =
      ofSession(limit) { if (hasLooked(it, limit)) SessionRecord.read(projectDir) else null }

  /** The same once it is done with all that it found, or is still at it when [limit] is over. */
  fun atRest(limit: TimeLimit = TimeLimit()): SessionRecord {
    while (true) {
      var session = now(limit)
      if (!session.working) return session
      // The next look tells what was saved meanwhile, and that the session is still alive.
      val isAtRest =
          until(minOf(WORK_MS, limit.leftMs)) {
            session = lastSaid()
            !session.working
          }
      if (!isAtRest && limit.isOver) return session
    }
  }

  /**
   * The session at rest, on a server with all that was saved before. Throws if it has none, or none
   * within [limit].
   */
  fun ready(limit: TimeLimit = TimeLimit()): SessionRecord = onServer(atRest(limit), limit)

  private fun onServer(session: SessionRecord, limit: TimeLimit): SessionRecord = session.also {
    NoServerException.notReady(it, limit)?.let { problem -> throw problem }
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
      val asked = ask(request, limit)
      val session =
          try {
            atRest(limit).also {
              if (!it.isOfSameSession(asked)) throw NoServerException.anotherOne()
            }
          } catch (e: NoServerException) {
            throw how.key?.startsOver?.called?.let(e::unsureOf) ?: e
          }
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
          SessionRequest.STOP.leave(projectDir).use { ask(it, TimeLimit()) }
        } catch (e: NoServerException) {
          // It may just have ended by itself, or for somebody else.
          if (SessionLock.isHeld(projectDir)) throw e
          return End(isNew = false)
        }
    val hasEnded =
        until(END_MS) {
          // Another one may have begun right after it.
          !SessionLock.isHeld(projectDir) ||
              SessionRecord.read(projectDir)?.isOfSameSession(asked) == false
        }
    if (!hasEnded) throw NoServerException.silentSession(asked)
    return End(isNew = true, lostWorld = worldLeftBy(asked))
  }

  /**
   * Why the world of [asked], which has ended, is not saved. **Null only when that is certain.**
   */
  private fun worldLeftBy(asked: SessionRecord): RoundProblem? {
    if (!SessionRecord.isThere(projectDir)) return null
    // Whoever has begun or started another one since has put away what this one had left.
    val left = SessionRecord.read(projectDir)?.takeIf { it.isOfSameSession(asked) }
    return when {
      left == null -> RoundProblem.WORLD_UNKNOWN
      // It was saved, and this is only why it never was ready.
      left.startProblem != null -> left.problem
      left.problem != null -> left.problem
      // It was killed.
      UnsavedServer.isThere(projectDir) -> RoundProblem.WORLD_LEFT
      else -> RoundProblem.WORLD_LOST
    }
  }

  /** The session takes a moment to notice that its [server] is gone. */
  fun awaitNews(server: String) {
    until(NEWS_MS) { lastSaid().let { it.working || it.server != server } }
  }

  /** The session knows of it once this returns, which is what that said before. */
  private fun ask(request: SessionRequest.Left, limit: TimeLimit): SessionRecord {
    var asked: SessionRecord? = null
    try {
      return ofSession(limit) {
        // Once one has taken it, there may be another one, as where the first was to stop.
        if (asked == null || !request.isTaken) asked = it
        // One of an older version looks as well, and leaves what it doesn't know.
        it.takeIf { hasLooked(it, limit) && request.isTaken && it.isOfSameSession(asked) }
      }
    } catch (e: NoServerException) {
      // One that ends may be gone before it can answer.
      return asked?.takeIf { !request.takeBack() } ?: throw e
    }
  }

  private fun hasLooked(session: SessionRecord, limit: TimeLimit): Boolean {
    val port = session.port ?: return false
    // One that is well has a moment for it, also when there is no more of the time.
    val patienceMs = minOf(answerMs, maxOf(limit.leftMs, LAST_LOOK_MS))
    return when (LookRequests.ask(port, patienceMs)) {
      LookRequests.Answer.LOOKED -> true
      LookRequests.Answer.SILENCE -> throw NoServerException.silentSession(session, limit)
      LookRequests.Answer.NOBODY -> false
    }
  }

  /** What the session says. It may have only just begun, or be about to say something else. */
  private fun lastSaid(): SessionRecord = ofSession(TimeLimit()) { it }

  private fun ofSession(
      limit: TimeLimit,
      ask: (SessionRecord) -> SessionRecord?,
  ): SessionRecord {
    var answer: SessionRecord? = null
    until(minOf(NEWS_MS, limit.leftMs)) {
      requireSession()
      answer = SessionRecord.read(projectDir)?.let(ask)
      answer != null
    }
    return answer ?: throw NoServerException.silentSession(SessionRecord.read(projectDir), limit)
  }

  private fun requireSession() {
    if (!SessionLock.isHeld(projectDir)) {
      throw NoServerException.noSession(projectDir)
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
    const val LAST_LOOK_MS = 500L
    val LIMITS = SessionLimits()

    /** The session looks that often, and may have to ask Propel then. */
    val NEWS_MS = LIMITS.watchMs + 2_500L

    /** What the session gives itself for that, and a moment more. */
    val END_MS = LIMITS.shutdownMs + LIMITS.lastKillMs + 5_000L
  }
}
