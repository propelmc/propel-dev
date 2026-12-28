package dev.propelmc.cli.session

import dev.propelmc.cli.propel.PropelApiException
import dev.propelmc.cli.propel.PropelUnreachableException
import dev.propelmc.cli.ui.TerminalUI
import dev.propelmc.cli.util.rethrowInterrupt
import java.io.File
import java.io.IOException

/**
 * What a session that was killed leaves to this one, and this one to the next should it be killed:
 * the server that has all that happened in the world since it was last saved ([UnsavedServer]).
 */
internal class LastSession(
    private val projectDir: File,
    private val ui: TerminalUI,
    private val host: ServerHost,
    private val states: StateKeeper,
) {
  private val unsaved = UnsavedServer.Keeper(projectDir)

  /** Whether nothing is left of it any more. */
  private var isDone = false

  /** The [server] of it, and when the build began that runs there. */
  class Left(val server: DevServer, val codeFrom: Long)

  /**
   * The server to go on with, if there is one: from here on it is saved and replaced as any other.
   * Null when there is none, and after the first time. Only for a session that has no server.
   *
   * Throws when Propel cannot say now what has become of it. That may be known the next time.
   */
  fun takeOver(): Left? {
    if (isDone) return null
    val left =
        when (val named = unsaved.read()) {
          null -> if (unsaved.isThere) lost("cannot be found: $UNREADABLE") else null
          else -> connectTo(named)
        }
    if (left == null) unsaved.clear()
    isDone = true // Not where that was broken off: then the end of the session takes it over.
    return left
  }

  private fun connectTo(named: UnsavedServer): Left? {
    val server =
        try {
          ui.spin("Connecting to the server of the last session...") { host.takeOver(named) }
        } catch (e: IOException) {
          e.rethrowInterrupt()
          if (e is PropelUnreachableException || (e as? PropelApiException)?.retryable == true) {
            throw e
          }
          return lost("cannot be used: ${e.message}")
        } ?: return lost("is gone")
    server.leftState = named.stateIn(projectDir)
    server.isPluginStopped = named.pluginStopped
    states.dependencies = server.companion?.dependencies.orEmpty() - named.plugin
    ui.status("The last session was killed. Its server still runs, and this one goes on with it")
    return Left(server, named.codeFrom)
  }

  private fun lost(why: String): Left? {
    ui.warning("The last session was killed, and its server $why")
    ui.status(StateKeeper.LOST)
    states.isWorldLost = true
    return null
  }

  /**
   * Names [server] to the next session, once the plugin of the build from [codeFrom] runs there.
   */
  fun leave(server: DevServer, codeFrom: Long) {
    val plan = server.plan ?: return // Without a companion, nobody can save it.
    unsaved.write(
        UnsavedServer(
            server.id,
            plan.selection.mode,
            plan.state.world.name,
            plan.metadata.pluginName,
            server.base?.devWorld?.name,
            codeFrom,
        )
    )
  }

  /** [server], which [leave] was told of, goes on. Its plugin may have been stopped to save it. */
  fun leaveStopped(server: DevServer?) {
    if (server?.isPluginStopped != true) return
    unsaved.read()?.let { unsaved.write(it.copy(pluginStopped = true)) }
  }

  /** What the server has is here now, or given up. Comes before another one takes its place. */
  fun leaveNothing() = unsaved.clear()

  private companion object {
    const val UNREADABLE = "${UnsavedServer.FILE} says too little"
  }
}
