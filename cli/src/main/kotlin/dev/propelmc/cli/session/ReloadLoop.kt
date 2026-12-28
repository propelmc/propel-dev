package dev.propelmc.cli.session

import dev.propelmc.cli.commands.CommandFailed
import dev.propelmc.cli.commands.DevOptions
import dev.propelmc.cli.commands.errorCodeOf
import dev.propelmc.cli.commands.failureOf
import dev.propelmc.cli.config.FileCopy
import dev.propelmc.cli.config.PropelTomlException
import dev.propelmc.cli.config.UnsupportedRecipeException
import dev.propelmc.cli.config.path
import dev.propelmc.cli.gradle.MetadataResult
import dev.propelmc.cli.gradle.ProjectFiles
import dev.propelmc.cli.gradle.ProjectMetadata
import dev.propelmc.cli.instant.BaselineTracker
import dev.propelmc.cli.instant.BuildCandidate
import dev.propelmc.cli.instant.InstantLane
import dev.propelmc.cli.ipc.CompanionWire
import dev.propelmc.cli.propel.PropelApiException
import dev.propelmc.cli.server.BaseSnapshot
import dev.propelmc.cli.ui.TerminalUI
import dev.propelmc.cli.ui.TerminalUI.PhaseEnd
import dev.propelmc.cli.util.formatDurationMs
import dev.propelmc.cli.util.rethrowInterrupt
import dev.propelmc.cli.watch.FileWatcher
import java.io.File
import java.io.IOException
import java.nio.file.Path

/** What has happened since the last round of the loop. */
internal class Changes(
    /** The files that changed, as the watcher reports them. */
    val files: Set<String>,
    /** Whether one of them is part of the server rather than of the plugin. */
    val server: Boolean,
    /** Take a fresh server, whatever changed. */
    val force: Boolean,
) {
  companion object {
    val NONE = Changes(emptySet(), server = false, force = false)
  }
}

/** The first of [paths] as it is in [projectDir], and how many more there are. */
internal fun shownPaths(projectDir: File, paths: Set<String>): String {
  val project = File(FileWatcher.pathOf(projectDir))
  val first = File(paths.first()).relativeToOrSelf(project).invariantSeparatorsPath.ifEmpty { "." }
  return if (paths.size == 1) first else "$first (+${paths.size - 1} more)"
}

/**
 * Keeps one server in step with the project. Everything here runs on the session's thread and
 * inside a [TerminalUI.phase], and each round says how its phase ends.
 *
 * Every round compiles, usually once ([BuildRuns]). Then a change takes the cheapest way that is
 * certain to be right:
 * 1. **Patch**: only method bodies changed, so [InstantLane] replaces them in the running server.
 * 2. **Swap**: the base snapshot is restored again in the place of the old server. Also where the
 *    recipe or a file that it names has changed, if that is nothing that the snapshot knows of.
 * 3. **Replace**: a server from another snapshot, since `propel.toml` changed or the plugin is part
 *    of the snapshot. It takes the old one's place as in a swap where Propel can do that. This is
 *    also how the first server starts.
 *
 * Whatever fails leaves the session running: with the old server as it was, or with none, and then
 * the next round starts one.
 */
internal class ReloadLoop(
    private val options: DevOptions,
    private val ui: TerminalUI,
    private val recipe: ProjectRecipe,
    private val build: ProjectBuild,
    private val host: ServerHost,
    private val limits: SessionLimits,
) {
  private val planner = Planner(options.mode, recipe, build)
  private val runs = BuildRuns(ui, build, recipe)
  private val buildNotices = BuildNotices(ui, recipe)
  private val notices = PluginNotices(ui, host::split, host.connections::logOf)
  private val news = ServerNews(ui, host, notices)
  private val problems = Problems(ui)
  /** What the next server gets of the world and the data, and what starts over. */
  val states =
      StateKeeper(
          ui,
          host,
          limits,
          notices,
          problems,
          startOver = if (options.freshWorld) StartOver.EVERYTHING else StartOver.NOTHING,
      )

  /** A snapshot that a server has started from, and what it was made for. */
  private class Base(val plan: Plan, val snapshot: BaseSnapshot)

  /** One build on its way to a server: [output] is what the compiler had left when it set out. */
  private class Delivery(val plan: Plan, val output: BuildCandidate, val began: Long)

  private var server: DevServer? = null

  /** As long as the world of [server] is not saved, it is named there. */
  private val lastSession = LastSession(options.projectDir, ui, host, states)

  /** Why the last round left the project's newest code on no server. Null when it runs. */
  val problem: RoundProblem?
    get() = problems.last

  /** When the round began that brought the code to the server that runs there. */
  private var codeFrom: Long? = null

  /**
   * What [server] runs on, or the last one did. Null when something that is in it has changed
   * since, or when nothing is certain about it because a server from it failed to start.
   */
  private var base: Base? = null

  /** What was said of snapshots that were made without a test player. */
  private val joinWarnings = mutableSetOf<String>()

  private val copier = RunningCopier(limits)
  private val lane = InstantLane(ui, options.instant)
  private val baseline = BaselineTracker()
  private var isFirstRound = true

  /** What was saved with changes to the server, by [Changes.files], and is on no server yet. */
  private val undelivered = mutableSetOf<String>()

  // ── Rounds ──────────────────────────────────────────────────────────

  /**
   * Builds the plugin and starts a server with it. Throws a [CommandFailed] for a project without a
   * plugin: there is nothing that a session could run.
   *
   * If an earlier session has left all that a server needs, one starts while Gradle compiles. It is
   * used if the build needs that very server, and is gone by the end of the round if not. One that
   * was killed has left its server as well, which is then this session's until there is another.
   */
  fun start(): PhaseEnd = reload(Changes.NONE)

  /** Brings [changes] to the server, or to a new one if there is none. */
  fun reload(changes: Changes): PhaseEnd = round { began ->
    take(changes)
    takeOver()
    val current = liveServer()
    if (isFirstRound && options.parallelStart && current == null) {
      planner.foresee()?.let(host::startEarly)
    }
    val compiled = compile(current, began) ?: return@round PhaseEnd.Waiting
    val next = planner.plan(compiled)
    if (current != null && !changes.force && !states.isToStartOver) {
      patch(current, next, began)?.let {
        return@round it
      }
    }
    update(current, next, began)
  }

  /** The plugins whose data is kept with the project's own, as the server has told, or none yet. */
  val dependencies: List<String>
    get() = states.dependencies.orEmpty()

  /** What the last round has come to, for others. It has a server only if the plugin runs there. */
  fun record(): SessionRecord {
    val playable = server?.takeIf { it.isPluginRunning } ?: return SessionRecord(problem = problem)
    return SessionRecord(
        server = playable.id,
        codeFrom = codeFrom,
        problem = problem,
        address = host.ports.addressOf(playable).toString(),
        ports =
            host.ports.extra
                .map { SessionRecord.Port(it.number, it.address.toString()) }
                .takeIf { it.isNotEmpty() },
    )
  }

  private fun take(changes: Changes) {
    if (changes.force) build.forget() else build.changed(changes.files)
    if (changes.server || recipe.mustReload) {
      notices.serverChanged()
      undelivered += changes.files
      val before = recipe.declared?.files.orEmpty()
      recipe.reload()
      // One that the recipe has only now is as much news as another content.
      undelivered += (recipe.declared?.files.orEmpty() - before.toSet()).map(::watchedPathOf)
      base = null
    }
  }

  /** Null when it failed, which has been said by then. */
  private fun compile(current: DevServer?, began: Long): ProjectMetadata? {
    current?.link?.sendStatus(CompanionWire.STATE_BUILDING)
    val built = runs.compile()
    val isFirst = isFirstRound
    isFirstRound = false
    when (val result = built.result) {
      is MetadataResult.Success -> {
        ui.success("Build succeeded", since(began))
        buildNotices.about(result.metadata)
        takeAlong(built.made, current)
        return result.metadata
      }
      is MetadataResult.TaskFailed -> buildFailed(current, began, result.reason)
      MetadataResult.NoPlugin -> {
        val hints = ProjectFiles.wayOut(options.projectDir)
        if (isFirst) throw CommandFailed(PropelApiException.NOT_FOUND, NO_PLUGIN, hints)
        problems.say(RoundProblem.BUILD_FAILED, "$NO_PLUGIN any more")
        current?.link?.sendStatus(CompanionWire.STATE_ERROR, message = "Build failed")
      }
    }
    return null
  }

  /**
   * A build can also have [made] what `propel.toml` names, such as the jar of a sibling project.
   * That goes to the server in the round of the build, and is nothing to start another one for.
   */
  private fun takeAlong(made: Set<String>, current: DevServer?) {
    if (made.isEmpty()) return
    if (current != null) {
      ui.status("Also new for the server: ${shownPaths(options.projectDir, made)}")
    }
    take(Changes(made, server = true, force = false))
  }

  /** What the build made for the server stays for the next one that succeeds. */
  private fun buildFailed(current: DevServer?, began: Long, reason: List<String>) {
    ui.error("Build failed", since(began))
    problems.keep(RoundProblem(RoundProblem.BUILD_FAILED, "The last build failed", reason))
    current?.link?.sendStatus(CompanionWire.STATE_ERROR, message = "Build failed")
  }

  /** The plan with the plugin's jar, for a server that takes it. Null as [compile] does it. */
  private fun packed(current: DevServer?, began: Long): Plan? {
    val built = runs.pack()
    val metadata = built.result.metadataOrNull
    if (metadata == null) {
      val reason = (built.result as? MetadataResult.TaskFailed)?.reason.orEmpty()
      buildFailed(current, began, reason)
      return null
    }
    takeAlong(built.made, current)
    return planner.plan(metadata)
  }

  /** Brings [next] into the running server, or returns null when it takes another server. */
  private fun patch(current: DevServer, next: Plan, began: Long): PhaseEnd? {
    val made = base?.plan ?: return null
    val isPatchable = next.hasCompanion && next.needsSameServerAs(made) && !current.isPluginStopped
    if (!isPatchable) return null
    val otherwise = if (next.isNative) "building a new snapshot" else "taking a fresh server"
    return lane.runOrEscalate(current.link, next.metadata, baseline, began, otherwise)
  }

  /** Puts a server with [plan] in the place of [current], if there is one. */
  private fun update(current: DevServer?, plan: Plan, began: Long): PhaseEnd {
    val output = lane.capture(plan.metadata)
    val next = if (plan.isNative) packed(current, began) ?: return PhaseEnd.Waiting else plan
    val delivery = Delivery(next, output, began)
    val made = base?.takeIf { next.canStartFromBaseOf(it.plan) && host.canRepeat(it.snapshot) }
    return if (current != null && made != null) swap(current, made.snapshot, delivery)
    else replace(made, delivery)
  }

  /**
   * Looks after the server between two rounds, and prints nothing. False when it is gone: then a
   * round with [reportCrash] follows.
   */
  fun isServerWell(): Boolean = server?.let(host.connections::isThere) ?: true

  /**
   * Uses the time between two rounds to have made what the next snapshot can do with, and to copy
   * what has changed in the world. Prints nothing, does not wait, and may be called whenever
   * nothing else is to be done.
   */
  fun useQuietTime() {
    server?.let(copier::beginIfDue)
    if (server?.state != null) base?.snapshot?.toWarm?.let(host.warmer::begin)
  }

  /** The round that follows when the server was not well. */
  fun reportCrash(): PhaseEnd {
    problems.say(PropelApiException.GUEST_CRASHED, "The server stopped unexpectedly")
    dropCrashed()
    ui.status("The next save starts a new server, and so does ${Key.SWAP.howToAnywhere}")
    return PhaseEnd.Waiting
  }

  /**
   * Saves the world and ends the server. False when the world could not be saved, also as the last
   * server had crashed or did not give it.
   */
  fun close(): Boolean {
    host.warmer.cancel()
    copier.stop()
    takeOver() // Whoever broke off the start before that has not given up the world.
    val current = server
    server = null
    if (current == null) {
      host.killAll()
      return !states.isWorldLost
    }
    var saved = StateKeeper.Saved.LOST
    ui.block {
      var isStopped = false
      try {
        saved = states.save(current, limits.finalSaveMs)
        if (saved == StateKeeper.Saved.NOT_YET) {
          warning("What changed in the world since it was last saved is lost")
        }
      } finally {
        isStopped = host.killAll(current)
      }
      if (isStopped || saved == StateKeeper.Saved.YES) lastSession.leaveNothing()
      if (isStopped) success("Server stopped")
    }
    return saved == StateKeeper.Saved.YES
  }

  /**
   * Runs one round. What goes wrong with Propel, the recipe or a file is said here, and the session
   * waits for a change that puts it right.
   */
  private fun round(work: (began: Long) -> PhaseEnd): PhaseEnd {
    val began = System.currentTimeMillis()
    copier.stop()
    problems.clear()
    try {
      val end = sayingProblems { work(began) }
      if (end == PhaseEnd.Watching) {
        codeFrom = began
        server?.let { lastSession.leave(it, began) }
      }
      return end
    } finally {
      host.discardUnused()
    }
  }

  private fun sayingProblems(work: () -> PhaseEnd): PhaseEnd {
    try {
      return work()
    } catch (e: PropelTomlException) {
      problems.say(errorCodeOf(e), e.headline, lines = e.problems)
    } catch (e: UnsupportedRecipeException) {
      problems.say(errorCodeOf(e), e.message.orEmpty())
    } catch (e: IOException) {
      e.rethrowInterrupt()
      (e as? PropelApiException)?.serverLog?.forEach(ui::serverLog)
      val failure = failureOf(e, ui.verbose)
      val lines = (e as? PropelApiException)?.problems.orEmpty() + failure.hints
      problems.say(errorCodeOf(e), failure.headline, lines = lines)
    }
    server?.let {
      it.link.sendStatus(CompanionWire.STATE_ERROR, message = "Reload failed")
      states.sayItStays(it)
    }
    return PhaseEnd.Waiting
  }

  // ── Servers ─────────────────────────────────────────────────────────

  /** The server, if it is there. A round may come before [reportCrash] can say that it is not. */
  private fun liveServer(): DevServer? {
    val current = server ?: return null
    if (host.connections.isThere(current)) return current
    ui.warning("The server has stopped unexpectedly")
    dropCrashed()
    return null
  }

  private fun dropCrashed() {
    drop(server)
    states.isWorldLost = true
    ui.status("What changed in the world since it was last saved is lost")
  }

  /** Has the server of a session that was killed, if there is one and nobody took it over yet. */
  private fun takeOver() {
    val left = lastSession.takeOver() ?: return
    server = left.server
    codeFrom = left.codeFrom
  }

  /** The [server] is about to go, and what it has is here or given up. */
  private fun letGo() {
    lastSession.leaveNothing()
    server = null
    baseline.reset()
  }

  private fun drop(current: DevServer?) {
    letGo()
    if (current == null) host.killAll() else host.kill(current)
  }

  /** The snapshot of [current] again, in its place, with whatever else [made] has. */
  private fun swap(current: DevServer, made: BaseSnapshot, delivery: Delivery): PhaseEnd {
    if (!states.handOver(current, delivery.plan)) return PhaseEnd.Waiting
    letGo()
    base = null
    val fresh =
        try {
          starting { host.reset(current) }
        } catch (e: IOException) {
          e.rethrowInterrupt()
          host.kill(current)
          if (e !is PropelApiException) throw e
          // A warm-up may have the room, which makes way for a new server only.
          if (e.isCapacityExhausted) return startFrom(made, isReused = true, delivery)
          if (!e.isSnapshotUnusable) throw e
          // Or it was the server that was gone, which says nothing about its snapshot.
          if (!e.isNotFound) host.forget(made)
          return replace(null, delivery)
        }
    return serve(fresh, Base(delivery.plan, made), delivery)
  }

  /**
   * A server from [made] or from another snapshot, in the place of the current one if there is one.
   * That one stays as long as it can: until its state is needed, which natively is in the snapshot,
   * or until Propel has no room for both. Where it turns out to be from the very snapshot, this is
   * a [swap].
   */
  private fun replace(made: Base?, delivery: Delivery): PhaseEnd {
    val next = delivery.plan
    if (next.isNative && !states.makeReady(server, next)) return PhaseEnd.Waiting
    val snapshot = made?.snapshot ?: prepareBeside(server, next.without(states.leaving))
    val current = server
    val isFromIt = snapshot != null && current?.base?.isSameAs(snapshot) == true
    return if (isFromIt && !next.isNative) swap(current, snapshot, delivery)
    else startFrom(snapshot, isReused = made != null, delivery)
  }

  /**
   * [found] is null when there is no room to make a snapshot before the old server is gone.
   * [isReused]: whether another server has started from it, in which case it may be gone by now.
   */
  private fun startFrom(found: BaseSnapshot?, isReused: Boolean, delivery: Delivery): PhaseEnd {
    val next = delivery.plan
    if (next.isNative) {
      if (!states.startOver(server, next)) {
        ui.status("Nobody waits for that any more, so the next snapshot has all that there is")
        return replace(null, delivery)
      }
    } else if (!states.handOver(server, next)) return PhaseEnd.Waiting
    val old = server.takeIf { found != null }
    if (found == null) drop(server) else letGo()
    base = null
    val snapshot =
        found
            ?: run {
              host.dispose()
              prepare(next, isBeside = false)
            }
    val fresh =
        try {
          starting { host.spawn(snapshot, next, old) }
        } catch (e: PropelApiException) {
          val isNew = !isReused && !snapshot.isRemembered
          if (isNew || !e.isSnapshotUnusable) throw e
          host.forget(snapshot)
          return replace(null, delivery)
        }
    return serve(fresh, Base(next, snapshot), delivery)
  }

  /**
   * The snapshot, or null when there is no room to build it as long as [current] runs, or whatever
   * an earlier session may have left behind.
   */
  private fun prepareBeside(current: DevServer?, next: Plan): BaseSnapshot? =
      try {
        prepare(next, isBeside = true)
      } catch (e: PropelApiException) {
        if (!e.isCapacityExhausted) throw e
        if (current != null) {
          ui.warning("There is no room for this beside the old server, which stops first")
        }
        null
      }

  private fun prepare(next: Plan, isBeside: Boolean): BaseSnapshot {
    val began = System.currentTimeMillis()
    // One that was built as a whole has the files in it that the layers go without.
    val onLayers = { leftOut: List<Path> ->
      if (server?.base?.isLayered == false) {
        notices.onlyOnce(options.projectDir, leftOut, undelivered)
      }
    }
    val snapshot =
        ui.spin("Preparing the snapshot...") {
          host.snapshot(next, isBeside, onLayers) { progress ->
            progress.msg?.let { ui.spinSubstatus("${progress.phase}: $it") }
          }
        }
    ui.success(
        if (snapshot.snapshot.cached) "Snapshot found" else "Snapshot built",
        since(began),
    )
    snapshot.notLayered?.let { reason ->
      "Built as a whole: $reason".lines().forEach(ui::status)
      snapshot.notLayeredInFull?.takeIf { ui.verbose }?.let { ui.status("Propel said: $it") }
    }
    if (!snapshot.snapshot.cached) notices.built(next)
    // Also of one that was there already: whoever joins a server from it waits just as long.
    snapshot.snapshot.joinWarning?.takeIf(joinWarnings::add)?.let(ui::joinWarning)
    return snapshot
  }

  private fun starting(start: () -> DevServer): DevServer {
    val began = System.currentTimeMillis()
    val fresh = ui.spin("Starting the server...", start)
    ui.success("Server started", since(began))
    return fresh
  }

  /** Makes [fresh] the server, and brings it what it takes to play there. */
  private fun serve(fresh: DevServer, made: Base, delivery: Delivery): PhaseEnd {
    server = fresh
    states.isWorldLost = false
    fresh.base = made.snapshot
    base = made
    val plan = delivery.plan
    if (plan.hasCompanion) {
      if (!deploy(fresh, made)) return PhaseEnd.Waiting
      fresh.plan = plan
      lane.confirmFullSwap(baseline, delivery.output, plan.metadata)
      fresh.companion?.sendDeployComplete()
      copier.started()
      sayWhatIsKept(plan)
    }
    undelivered.clear()
    val total = since(delivery.began)
    fresh.link.sendStatus(CompanionWire.STATE_READY, duration = total)
    ui.totalTime(total)
    news.tell(fresh, made.snapshot, plan, lane.bannerState(fresh.link))
    return PhaseEnd.Watching
  }

  /** Brings the state and the plugin to [fresh]. False when the plugin does not run there. */
  private fun deploy(fresh: DevServer, made: Base): Boolean {
    val plan = made.plan
    val began = System.currentTimeMillis()
    val plugin = plan.metadata.pluginName
    val companion =
        checkNotNull(fresh.companion) { "only a server with a companion is deployed to" }
    // A server that has yet to get them cannot tell.
    val toInstall = made.snapshot.toInstall.map { it.jar.descriptor.name }
    states.dependencies = toInstall.ifEmpty { companion.dependencies - plugin }
    val deployer = Deployer(options.projectDir, companion, plan, made.snapshot, limits)
    val failure = ui.spin("Loading $plugin...", deployer::deploy)
    fresh.log.pluginRuns(failure == null)
    if (failure == null) {
      ui.success("$plugin loaded", since(began))
      notices.started(fresh.id, plan, made.snapshot, deployer.notRunning)
      fresh.loopbackPorts = deployer.loopbackPorts
      fresh.unkept = deployer.unkept
      fresh.isShortOfMemory =
          deployer.freeMemoryMib?.let { it < ServerNews.LITTLE_MEMORY_MIB } == true
      return true
    }
    if (Thread.interrupted()) throw InterruptedException() // Then that is why.
    val took = since(began)
    val own = if (failure.isOwn) notices.whyNotEnabled(fresh.id, plan.metadata) else null
    val problem = own?.let { "$plugin did not load: ${it.error}" } ?: failure.problem
    companion.sendStatus(CompanionWire.STATE_ERROR, message = problem)
    companion.sendDeployFailed()
    val lines = listOfNotNull(own?.place?.let { "at $it" }, failure.hint)
    problems.say(RoundProblem.PLUGIN_FAILED, problem, took, lines)
    notices.started(fresh.id, plan, made.snapshot, deployer.notRunning)
    if (!fresh.seemsUp) drop(fresh)
    return false
  }

  // ── What to say ─────────────────────────────────────────────────────

  /** Whoever saves a file that is only copied where it is missing may wait for it to show. */
  private fun sayWhatIsKept(plan: Plan) {
    val saved = plan.recipe.files.filter { watchedPathOf(it) in undelivered }
    for ((file, own) in plan.state.keptOver(saved, dependencies)) {
      ui.status("${file.src} is not copied: the server keeps its own ${file.path} (if_missing)")
      ui.status("To start from yours, end the session and delete $own")
    }
  }

  /** The source of [file] as it is in [Changes.files]. */
  private fun watchedPathOf(file: FileCopy) =
      FileWatcher.pathOf(options.projectDir.resolve(file.src))

  private fun since(began: Long) = formatDurationMs(System.currentTimeMillis() - began)

  private companion object {
    const val NO_PLUGIN = "There is no plugin in this project"
  }
}
