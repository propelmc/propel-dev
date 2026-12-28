package dev.propelmc.cli.session

import dev.propelmc.cli.propel.ExecRequest
import dev.propelmc.cli.propel.ExecResult
import dev.propelmc.cli.propel.PropelApiException
import dev.propelmc.cli.propel.PropelClient
import dev.propelmc.cli.util.TimeLimit
import dev.propelmc.cli.util.rethrowInterrupt
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * The server of the session that runs in [projectDir], for another process than the session's. It
 * is another one after each full reload, and this follows it.
 *
 * A command only goes to a server that has all that was saved before. If the session cannot bring
 * that to any, this throws a [NoServerException], unless [allowOld] is set and there still is one
 * with older code.
 */
internal class RunningServer(
    projectDir: File,
    private val allowOld: Boolean = false,
    private val session: RunningSession = RunningSession(projectDir),
    private val connect: () -> PropelClient,
) {
  /**
   * What came of a command: the [result], and all that was [logged] of it. Those are other lines
   * where a match was in the middle of a log entry.
   */
  class Answer(val result: ExecResult, val logged: List<String>)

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
  fun exec(request: ExecRequest): Answer {
    ranOn = null
    usable(session.atRest()) // Nobody wakes Propel for a server that is not there.
    connect().use { client ->
      var latest = session.atRest() // That may have taken a while.
      while (true) {
        val server = usable(latest)
        val began = System.nanoTime()
        try {
          val result = client.exec(server, request)
          ranOn = latest
          return Answer(result, result.lines + restOf(result, client, server))
        } catch (e: PropelApiException) {
          if (e.code == PropelApiException.INVALID_ARGUMENT) throw e
          // Only a server that was waited for to the last is certain to be there still. Propel also
          // says that nothing matched when the log ended without it.
          val took = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - began)
          val isThere = e.code == PropelApiException.EXPECT_NOT_MATCHED && took >= request.timeoutMs
          if (!isThere) session.awaitNews(server)
          val next = session.atRest()
          if (next.server == server) {
            ranOn = latest
            throw e
          }
          latest = next
        }
      }
    }
  }

  /**
   * What belongs to the last entry of the log that [result] has, if that is what matched. The
   * server logs it at once, but it may take a moment to get here.
   */
  private fun restOf(result: ExecResult, client: PropelClient, server: String): List<String> {
    val from = result.offsetTo?.takeIf { result.matched && ThrownByCommand.mayGoOn(result.lines) }
    from ?: return emptyList()
    val limit = TimeLimit(REST_WAIT_MS)
    var before = 0
    while (true) {
      val after = mutableListOf<String>()
      try {
        client
            .streamLogs(server, follow = false, from) { after += it.text }
            .use { it.join(limit.leftMs) }
      } catch (e: IOException) {
        e.rethrowInterrupt()
        return emptyList() // A server that is gone by now has said what was asked for.
      }
      val rest = after.takeWhile { !LOG_STAMP.containsMatchIn(it) }
      val isWhole = rest.size < after.size || rest.isNotEmpty() && rest.size == before
      if (isWhole || limit.isOver) return rest
      before = rest.size
      Thread.sleep(REST_POLL_MS)
    }
  }

  /** The server of the session [at rest][RunningSession.atRest], if a command can go there. */
  private fun usable(session: SessionRecord): String {
    val trouble = session.trouble
    if (session.server != null && (trouble == null || allowOld)) return session.server
    val left = session.whatIsLeft()
    val hint = if (session.server == null) left else "$left. For that, add $ALLOW_OLD"
    throw NoServerException(trouble ?: SessionRecord.NOTHING_RUNS, hint)
  }

  companion object {
    private const val REST_WAIT_MS = 500L
    private const val REST_POLL_MS = 50L

    /** The option of `propel dev exec`. */
    const val ALLOW_OLD = "--allow-old"
  }
}
