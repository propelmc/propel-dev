package dev.propelmc.cli.session

import dev.propelmc.cli.config.FileCopy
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

  /** What the next server begins without, by [makeReady]. It is still there until [startOver]. */
  var leaving = StartOver.NOTHING
    private set

  /** What has gone with [startOver] since the session was last at rest. */
  private var gone = StartOver.NOTHING

  /** The plugins whose data that was. Null as long as nobody knows. */
  private var forgotten: Set<String>? = null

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
   * none comes, that ends with [settle].
   */
  fun startOverWithout(what: StartOver, isWanted: () -> Boolean) {
    wishes += Wish(what, isWanted)
  }

  /**
   * What has become of all that was to start over: it was [kept], or has [startedOver], and if that
   * was the data of other plugins only, that of [plugins].
   */
  class Outcome(val kept: StartOver, val startedOver: StartOver, val plugins: List<String>?)

  /**
   * Whatever was to start over and has not stays. **A wish to delete something is for the reload
   * that it was made for**, and never comes true with a later one that nobody thinks of it for.
   */
  fun settle(): Outcome {
    val kept = wishes.maxOfOrNull { it.what }?.takeIf { it > gone } ?: StartOver.NOTHING
    val plugins = forgotten?.sorted()?.takeIf { gone == StartOver.DEPENDENCIES }
    return Outcome(kept, startedOver = gone, plugins).also {
      wishes.clear()
      gone = StartOver.NOTHING
      forgotten = null
    }
  }

  /** What somebody still wants to start over. Without the companion, no server is given any. */
  private fun wanted(next: Plan): StartOver =
      wishes.filter { next.hasCompanion && it.isWanted() }.maxOfOrNull { it.what }
          ?: StartOver.NOTHING

  /** The state whose world has been made ready in this session. */
  private var prepared: DevState? = null

  /** [makeReady] and [startOver] in one, for a server that takes the place of [current] now. */
  fun handOver(current: DevServer?, next: Plan): Boolean {
    do if (!makeReady(current, next)) return false while (!startOver(current, next))
    return true
  }

  /**
   * Makes the state ready for [next], with what [current] has now unless it starts over. False when
   * [current] has to stay.
   *
   * [current] keeps its state until it goes, also when the world starts over. A server for [next]
   * may never come, and then what happens on [current] from here on is worth saving.
   */
  fun makeReady(current: DevServer?, next: Plan): Boolean {
    leaving = wanted(next)
    val newWorld = leaving == StartOver.EVERYTHING
    val isReady = !next.hasCompanion || !newWorld && next.state.isSameWorldAs(prepared)
    // Before the plugin is stopped or a world thrown away for a seed that is not there.
    if (!isReady) next.state.requireSeed()
    if (newWorld) return true
    if (current != null && save(current, limits.saveMs, next) == Saved.NOT_YET) {
      sayItStays(current)
      return false
    }
    if (!isReady) prepare(next.state, DevState::prepare)
    leaving = wanted(next) // To save the world can take a while.
    return true
  }

  /**
   * Deletes what the server for [next] begins without: right before [current] goes, as then nobody
   * gets it back. False when nobody waits for that any more. Nothing is deleted then, and the
   * server needs what [makeReady] says now.
   */
  fun startOver(current: DevServer?, next: Plan): Boolean {
    if (wanted(next) < leaving) return false
    if (leaving != StartOver.NOTHING) {
      val before = next.state.whatIsThere()
      try {
        if (leaving == StartOver.EVERYTHING) prepare(next.state, DevState::reset)
        else forgetDependencies(next)
      } catch (e: IOException) {
        // As long as [current] goes on it has all of that, and the next reload saves it.
        if (current == null && next.state.whatIsThere() != before) gone = maxOf(gone, leaving)
        throw e
      }
      gone = maxOf(gone, leaving)
    }
    wishes.removeAll { it.what <= leaving || !next.hasCompanion }
    return true
  }

  fun sayItStays(current: DevServer) =
      ui.status(
          if (current.isPluginStopped) "The old server goes on, but without the plugin"
          else "The server goes on as it is"
      )

  private fun prepare(state: DevState, how: DevState.() -> SeedWorldTracker.State) {
    prepared = null
    val found = state.how()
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
    val names = next.state.forgetDependencies(dependencies)
    forgotten = forgotten.orEmpty() + names
    if (names.isEmpty()) ui.status(SessionRecord.NO_DATA)
    else ui.success("Data of ${names.joinToString()} starts fresh")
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
   * Whoever saves a file that is only copied where it is missing may wait for it to show. For those
   * of [plan] that were just [saved].
   */
  fun sayWhatIsKept(plan: Plan, saved: List<FileCopy>) {
    for ((file, own) in plan.state.keptOver(saved, dependencies.orEmpty())) {
      ui.status("${file.src} is not copied: the server keeps its own ${file.path} (if_missing)")
      ui.status("To start from yours, end the session and delete $own")
    }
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
          val isThere = host.connections.isThere(current, timeoutMs)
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
        // Of one that was taken over, nobody knows any more what it was for.
        (current.plan ?: next)?.let { notices.lost(result.value.lost, was = it, next = next ?: it) }
        notices.lostFiles(result.value.lostFiles)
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
        ui.warning("The server did not save its world")
        ui.status(LOST)
        if (current.isShortOfMemory) ui.status("It is short of memory. ${ServerNews.MORE_MEMORY}")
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

  companion object {
    /** For whatever ends a server that did not give its state. */
    const val LOST = "What changed in the world since it was last saved is lost"
  }
}
