package dev.propelmc.cli.session

import dev.propelmc.cli.config.path
import dev.propelmc.cli.ipc.CompanionWire
import dev.propelmc.cli.ipc.TransferResult
import dev.propelmc.cli.sync.StateSync
import dev.propelmc.cli.sync.SyncPaths
import dev.propelmc.cli.ui.TerminalUI
import dev.propelmc.cli.util.formatDurationMs
import dev.propelmc.cli.util.rethrowInterrupt
import dev.propelmc.cli.world.SeedWorldTracker
import dev.propelmc.cli.world.SyncScope
import java.io.IOException

/** What the next server does not get from the one before it. Each includes those before it. */
internal enum class StartOver(
    /** What that is called where the session tells others what it has [SessionRecord.kept]. */
    val called: String? = null,
) {
  NOTHING,

  /** The data of the plugins that start with the project's. The world and its own data stay. */
  DEPENDENCIES("data"),
  EVERYTHING("world"),
}

/**
 * Hands the project's [DevState] from one server to the next: fetches what the old one has, and
 * makes ready on disk what the new one gets.
 */
internal class StateKeeper(
    private val ui: TerminalUI,
    private val host: ServerHost,
    private val limits: SessionLimits,
    private val notices: PluginNotices,
    private val problems: Problems,
    startOver: StartOver,
) {
  /** Somebody wants [what] to start over, if [isWanted] still says so when it is about to go. */
  private class Wish(val what: StartOver, val isWanted: () -> Boolean)

  private val wishes = mutableListOf(Wish(startOver) { true })

  /** Whether the last server is gone with what changed there, and no other one has come since. */
  var isWorldLost = false

  /** Whether anything is to start over, which takes another server. */
  val isToStartOver: Boolean
    get() = wishes.any { it.what != StartOver.NOTHING }

  /**
   * The plugins whose data is kept beside that of the project's, by what the last server was given
   * or has told. Null before that.
   */
  var dependencies: List<String>? = null

  /** What has come of the state of a server that is to go. */
  enum class Saved {
    /** All of it is here, or there was none. */
    YES,
    /** It is still on the server, as it could not be put away here. */
    NOT_YET,
    /** The server did not give it, and may never do so again. */
    LOST,
  }

  /**
   * Has the next server begin without [what], and without what it was already to begin without. If
   * none comes, that ends with [keepTheRest].
   */
  fun startOverWithout(what: StartOver, isWanted: () -> Boolean) {
    wishes += Wish(what, isWanted)
  }

  /**
   * Whatever was to start over and has not stays, which is what this returns. **A wish to delete
   * something is for the reload that it was made for**, and never comes true with a later one that
   * nobody thinks of it for.
   */
  fun keepTheRest(): StartOver {
    val kept = wishes.maxOfOrNull { it.what } ?: StartOver.NOTHING
    wishes.clear()
    return kept
  }

  /** The state whose world has been made ready in this session. */
  private var prepared: DevState? = null

  /**
   * Makes the state ready for [next], with what [current] has now unless it starts over. False when
   * [current] has to stay.
   *
   * [current] keeps its state until it goes, also when the world starts over. A server for [next]
   * may never come, and then what happens on [current] from here on is worth saving.
   */
  fun handOver(current: DevServer?, next: Plan): Boolean {
    val startOver = wishes.filter { it.isWanted() }.maxOfOrNull { it.what } ?: StartOver.NOTHING
    val newWorld = startOver == StartOver.EVERYTHING
    val isReady = !next.hasCompanion || !newWorld && next.state.isSameWorldAs(prepared)
    // Before the plugin is stopped or a world thrown away for a seed that is not there.
    if (!isReady) next.state.requireSeed()
    if (current != null && !newWorld && save(current, limits.saveMs, next) == Saved.NOT_YET) {
      sayItStays(current)
      return false
    }
    if (!isReady) prepare(next.state, newWorld)
    // Without the companion a server is given nothing, and nothing has to go.
    if (startOver == StartOver.DEPENDENCIES && next.hasCompanion) forgetDependencies(next)
    wishes.removeAll { it.what <= startOver || !next.hasCompanion }
    return true
  }

  fun sayItStays(current: DevServer) =
      ui.status(
          if (current.isPluginStopped) "The old server goes on, but without the plugin"
          else "The server goes on as it is"
      )

  private fun prepare(state: DevState, newWorld: Boolean) {
    val found = if (newWorld) state.reset() else state.prepare()
    prepared = state
    when (found) {
      SeedWorldTracker.State.SEEDED ->
          ui.success("World '${state.world.name}' copied from ${state.world.seedPath}")
      SeedWorldTracker.State.NEW -> ui.success("World '${state.world.name}' starts fresh")
      SeedWorldTracker.State.DRIFTED ->
          ui.warning(
              "Seed world in propel.toml changed. ${Key.RESET_WORLD.howToAnywhere} starts " +
                  "the dev world over from it"
          )
      SeedWorldTracker.State.KEPT -> {}
    }
  }

  private fun forgetDependencies(next: Plan) {
    val forgotten = next.state.forgetDependencies(dependencies)
    if (forgotten.isEmpty()) ui.status("No other plugin had any data to start over")
    else ui.success("Data of ${forgotten.joinToString()} starts fresh")
    val kept =
        next.state.keptOver(next.recipe.files, dependencies = emptyList()).keys.filter {
          it.path != SyncPaths.OPS
        }
    if (kept.isEmpty()) return
    val plugin = next.metadata.pluginName
    ui.status(
        "$plugin keeps its own data, so these are not copied again: " +
            "${kept.joinToString { it.src }} (if_missing)"
    )
    ui.status("${Key.RESET_WORLD.howToAnywhere} starts that over as well, and the world")
  }

  /**
   * Fetches the world, the players and the plugins' data from [current], within [timeoutMs], for a
   * server for [next] if one follows. Where they are [not here yet][Saved.NOT_YET], nothing may
   * take that server's place.
   *
   * A server that does not answer at all is different. It may never do so again, as with a plugin
   * that blocks the main thread, and the fix for that is what the developer is trying to load.
   */
  fun save(current: DevServer, timeoutMs: Long, next: Plan? = null): Saved {
    val state = current.state ?: return Saved.YES
    val began = System.currentTimeMillis()
    val result =
        ui.spin("Saving the world...") {
          val deadline = began + timeoutMs
          val isThere = current.seemsUp || host.recover(current, timeoutMs)
          val companion = current.companion
          if (!isThere || companion == null) TransferResult.ServerExited
          else {
            companion.sendStatus(CompanionWire.STATE_SAVING)
            current.isPluginStopped = true
            val left = (deadline - System.currentTimeMillis()).coerceAtLeast(0)
            pull(
                StateSync(state.store, companion, left),
                state.scopeWith(companion.dependencies),
            )
          }
        }
    when (result) {
      is TransferResult.Ok -> {
        ui.success("World saved", formatDurationMs(System.currentTimeMillis() - began))
        if (result.value.skipped.isNotEmpty()) {
          ui.warning("Left out, as no other system could read it: ${result.value.skipped.first()}")
        }
        current.plan?.let { notices.lost(result.value.lost, was = it, next = next ?: it) }
        return Saved.YES
      }
      is TransferResult.Failed -> {
        problems.say(
            RoundProblem.FLUSH_FAILED,
            "The world could not be saved: ${result.message}",
        )
        current.link.sendStatus(CompanionWire.STATE_ERROR, message = "The world could not be saved")
        return Saved.NOT_YET
      }
      TransferResult.TimedOut,
      TransferResult.ServerExited -> {
        ui.warning("The server did not save its world. What changed since the last reload is lost")
        isWorldLost = true
        return Saved.LOST
      }
    }
  }

  private fun pull(sync: StateSync, scope: SyncScope): TransferResult<StateSync.Pulled> =
      try {
        sync.pull(scope)
      } catch (e: IOException) {
        e.rethrowInterrupt()
        TransferResult.Failed(e.message ?: e.javaClass.simpleName)
      }
}
