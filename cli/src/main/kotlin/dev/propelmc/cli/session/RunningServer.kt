package dev.propelmc.cli.session

import dev.propelmc.cli.config.HumanDuration
import dev.propelmc.cli.propel.ExecRequest
import dev.propelmc.cli.propel.ExecResult
import dev.propelmc.cli.propel.PropelApiException
import dev.propelmc.cli.propel.PropelClient
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * No server has what was last saved, or there is no session at all. [problem] is for the user, and
 * [hint] says what to do.
 */
internal class NoServerException(val problem: RoundProblem, val hint: String) :
    Exception(problem.message) {
  companion object {
    fun noSession() =
        NoServerException(
            RoundProblem(
                PropelApiException.NOT_FOUND,
                "No 'propel dev' is running in this project",
            ),
            "Start one there with 'propel dev'",
        )

    /** It is suspended, or stuck, or cannot write its [SessionRecord], or is of another version. */
    fun silentSession() =
        NoServerException(
            RoundProblem(
                PropelApiException.NOT_FOUND,
                "The 'propel dev' of this project does not answer",
            ),
            "Go on with it if it is suspended, or stop it and start it again",
        )
  }
}

/**
 * The server of the session that runs in [projectDir], for another process than the session's. It
 * is another one after each full reload, and this follows it.
 *
 * A command only goes to a server that has all that was saved before. If the session cannot bring
 * that to any, this throws a [NoServerException], unless [allowOld] is set and there still is one
 * with older code.
 */
internal class RunningServer(
    private val projectDir: File,
    private val allowOld: Boolean = false,
    /** For the session to answer a request, which takes it no longer than a look at the files. */
    private val answerMs: Long = LookRequests.ANSWER_MS,
    private val connect: () -> PropelClient,
) {
  /**
   * What the session said of the server that the last command was carried out on, whether it did
   * there what was expected or not. Null when it got to none.
   */
  var ranOn: SessionRecord? = null
    private set

  /**
   * Has the console run a line once the plugin runs: first the session gets to finish what it is
   * at, however long that takes. If the server is replaced before the command is done, the next one
   * gets it as well, as nothing of what it did or printed there is certain to have been carried
   * over. What is saved later and leaves the server as it is changes nothing about its answer.
   */
  fun exec(request: ExecRequest): ExecResult {
    ranOn = null
    usable(atRest()) // Nobody wakes Propel for a server that is not there.
    connect().use { client ->
      var session = atRest() // That may have taken a while.
      while (true) {
        val server = usable(session)
        val began = System.nanoTime()
        try {
          return client.exec(server, request).also { ranOn = session }
        } catch (e: PropelApiException) {
          if (e.code == PropelApiException.INVALID_ARGUMENT) throw e
          // Only a server that was waited for to the last is certain to be there still. Propel also
          // says that nothing matched when the log ended without it.
          val took = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - began)
          val isThere = e.code == PropelApiException.EXPECT_NOT_MATCHED && took >= request.timeoutMs
          if (!isThere) awaitNews(server)
          val next = atRest()
          if (next.server == server) {
            ranOn = session
            throw e
          }
          session = next
        }
      }
    }
  }

  /** What the session says once it has looked for changes and is done with all that it found. */
  private fun atRest(): SessionRecord {
    while (true) {
      val session = lookAgain()
      if (!session.working) return session
      // The next look tells what was saved meanwhile, and that the session is still alive.
      until(WORK_MS) { !session().working }
    }
  }

  /** The server in [session], if a command can go there. */
  private fun usable(session: SessionRecord): String {
    val problem = session.problem
    if (session.server != null && (problem == null || allowOld)) return session.server
    throw NoServerException(problem ?: NOTHING_RUNS, hintFor(session))
  }

  private fun hintFor(session: SessionRecord) =
      if (session.server == null) "The next save starts another server"
      else
          "The server still runs the code from ${ageOf(session.codeFrom)}. For that, add $ALLOW_OLD"

  /** A session takes a moment to notice that its [server] is gone. */
  private fun awaitNews(server: String) =
      until(NEWS_MS) { session().let { it.working || it.server != server } }

  /** What the session says. It may have only just begun, or be about to say something else. */
  private fun session(): SessionRecord = ofSession { it }

  /** What the session says once it has looked for changes that nobody has told it of. */
  private fun lookAgain(): SessionRecord = ofSession { before ->
    when (before.port?.let { LookRequests.ask(it, answerMs) }) {
      LookRequests.Answer.LOOKED -> SessionRecord.read(projectDir)
      LookRequests.Answer.SILENCE -> throw NoServerException.silentSession()
      else -> null
    }
  }

  private fun ofSession(ask: (SessionRecord) -> SessionRecord?): SessionRecord {
    var answer: SessionRecord? = null
    until(NEWS_MS) {
      if (!SessionLock.isHeld(projectDir)) throw NoServerException.noSession()
      answer = SessionRecord.read(projectDir)?.let(ask)
      answer != null
    }
    return answer ?: throw NoServerException.silentSession()
  }

  /** Waits until [isDone], for [limitMs] at the most. */
  private fun until(limitMs: Long, isDone: () -> Boolean) {
    val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(limitMs)
    while (!isDone() && System.nanoTime() < deadline) Thread.sleep(LOOK_MS)
  }

  companion object {
    /** The option of `propel dev exec`. */
    const val ALLOW_OLD = "--allow-old"
    private const val LOOK_MS = 50L
    private const val WORK_MS = 5_000L
    private const val SECOND_MS = 1_000L

    /** The session looks that often, and may have to ask Propel then. */
    private val NEWS_MS = SessionLimits().watchMs + 2_500L

    private val NOTHING_RUNS =
        RoundProblem(RoundProblem.PLUGIN_FAILED, "The plugin is not running on any server")

    /** How long ago [since] was, to the second. */
    fun ageOf(since: Long?): String {
      val seconds = (System.currentTimeMillis() - (since ?: 0)).coerceAtLeast(0) / SECOND_MS
      return "${HumanDuration(seconds * SECOND_MS)} ago"
    }
  }
}
