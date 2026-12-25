package dev.propelmc.cli.instant

import dev.propelmc.cli.gradle.ProjectMetadata
import dev.propelmc.cli.ipc.CompanionWire
import dev.propelmc.cli.ipc.InstantSwapRequest
import dev.propelmc.cli.ipc.InstantSwapStatus
import dev.propelmc.cli.ipc.InstantWaitResult
import dev.propelmc.cli.ipc.newRequestId
import dev.propelmc.cli.ui.TerminalUI
import dev.propelmc.cli.ui.TerminalUI.PhaseEnd
import dev.propelmc.cli.util.formatDurationMs
import java.io.File

/**
 * What one attempt came to. [Patched] and [NoChange] end the rebuild, [Escalate] and [Disabled]
 * fall through to the full swap.
 */
internal sealed class InstantOutcome {
  data class Patched(val patchedCount: Int, val durationMs: Long) : InstantOutcome()

  /** The rebuild changed no bytecode or resource the server could observe. */
  object NoChange : InstantOutcome()

  /** Swap the whole server, and say why: the lane looked and declined to vouch. */
  data class Escalate(val reason: String) : InstantOutcome()

  /** Switched off with `--no-instant`: swap silently, the user knows. */
  object Disabled : InstantOutcome()
}

/** What the banner at the start of a session says about the lane. */
internal sealed class InstantBanner {
  /** On, and checked against the live server. */
  object Armed : InstantBanner()

  /** Switched off by the user, who need not be told. */
  object Disabled : InstantBanner()

  /** On, but the live server cannot patch. [reason] is meant for the user. */
  data class Unavailable(val reason: String) : InstantBanner()
}

/**
 * The fast lane in front of the full swap: classify what the last compile changed against the build
 * the server is confirmed to run, and when only method bodies changed, patch them into the running
 * server. Anything else escalates with a named reason, at the cost of the one swap it would have
 * taken anyway.
 *
 * One lane serves a whole session, with every server in it.
 */
internal class InstantLane(
    private val ui: TerminalUI,
    private val enabled: Boolean,
) {

  private companion object {
    /**
     * A patch is near-instant, but the companion applies it on the server's next tick, so this has
     * to cover a stalled main thread (chunk generation, a long GC). Any tighter and a slow tick
     * turns into a needless full swap.
     */
    const val REPORT_TIMEOUT_MS = 10_000L
  }

  private val classifier = ChangeClassifier()

  // An escalated rebuild captures the same output three times: for the attempt, before the server
  // gets it, and when its swap is confirmed.
  private val captureCache = CaptureCache()

  /**
   * Runs one attempt for [build], which has just been compiled. A patch never pays for a jar. The
   * caller prints the outcome.
   */
  fun attempt(
      companion: CompanionLink,
      build: ProjectMetadata,
      baseline: BaselineTracker,
  ): InstantOutcome {
    if (!enabled) return InstantOutcome.Disabled
    val confirmed = baseline.confirmed()
    return when {
      !companion.isConnected -> InstantOutcome.Escalate("server not running")
      confirmed == null -> InstantOutcome.Escalate("no confirmed baseline yet")
      build.classesDirs.isEmpty() ->
          InstantOutcome.Escalate("no class output dirs in build metadata")
      companion.capability == RedefineCapability.NONE ->
          InstantOutcome.Escalate("server JVM reports no redefine capability")
      else -> {
        val candidate = capture(build)
        val changes = compare(confirmed, candidate, build.mainClass)
        when (changes?.requirement) {
          null -> InstantOutcome.Escalate("could not compare the classes")
          RedefineRequirement.NONE -> InstantOutcome.NoChange
          RedefineRequirement.UNSAFE ->
              InstantOutcome.Escalate(
                  changes.escalations.firstOrNull()?.description ?: "unsafe change"
              )
          RedefineRequirement.BODY_ONLY ->
              patch(companion, build.pluginName, baseline, candidate, changes)
        }
      }
    }
  }

  /**
   * What changed, or null for classes that the [classifier] has trouble with. A fresh server has
   * none, so the session goes on.
   */
  private fun compare(old: BuildCandidate, new: BuildCandidate, mainClass: String) =
      try {
        classifier.classify(old, new, mainClass)
      } catch (@Suppress("TooGenericExceptionCaught") _: Exception) {
        null
      } catch (_: StackOverflowError) {
        null
      }

  /**
   * One [attempt] and its report: how the phase ended when the lane handled the rebuild, or null
   * when the caller must run its full swap, which [fallbackLabel] names.
   */
  fun runOrEscalate(
      companion: CompanionLink,
      build: ProjectMetadata,
      baseline: BaselineTracker,
      startedAt: Long,
      fallbackLabel: String,
  ): PhaseEnd? =
      when (val outcome = attempt(companion, build, baseline)) {
        is InstantOutcome.Patched -> {
          val total = formatDurationMs(System.currentTimeMillis() - startedAt)
          val classes = if (outcome.patchedCount == 1) "class" else "classes"
          ui.success(
              "Patched ${outcome.patchedCount} $classes (instant)",
              formatDurationMs(outcome.durationMs),
          )
          ui.totalTime(total)
          companion.sendStatus(CompanionWire.STATE_READY, duration = total)
          PhaseEnd.Watching
        }
        InstantOutcome.NoChange -> {
          ui.success("No code changes")
          companion.sendStatus(CompanionWire.STATE_READY)
          PhaseEnd.Watching
        }
        is InstantOutcome.Escalate -> {
          ui.info("Instant:", "${outcome.reason} — $fallbackLabel")
          null
        }
        InstantOutcome.Disabled -> null
      }

  private fun patch(
      companion: CompanionLink,
      pluginName: String,
      baseline: BaselineTracker,
      candidate: BuildCandidate,
      changes: InstantClassification,
  ): InstantOutcome {
    val request =
        InstantSwapRequest(
            requestId = newRequestId(),
            pluginName = pluginName,
            classes = changes.patches.map { InstantSwapRequest.entry(it) },
        )
    val start = System.currentTimeMillis()
    if (!companion.sendInstantSwap(request)) {
      return InstantOutcome.Escalate("companion connection unavailable")
    }
    val answer =
        ui.spin("Patching $pluginName...") {
          companion.awaitInstantReport(request.requestId, REPORT_TIMEOUT_MS)
        }
    return when (answer) {
      is InstantWaitResult.Answered ->
          if (answer.report.status == InstantSwapStatus.OK) {
            baseline.confirmPatched(candidate, answer.report.appliedClasses)
            InstantOutcome.Patched(answer.report.patched, System.currentTimeMillis() - start)
          } else {
            InstantOutcome.Escalate(answer.report.reason ?: "patch not applied")
          }
      InstantWaitResult.TimedOut -> InstantOutcome.Escalate("no patch answer from the companion")
      InstantWaitResult.ServerExited -> InstantOutcome.Escalate("server exited during the patch")
    }
  }

  /** The output of [build] as it is on disk now. */
  fun capture(build: ProjectMetadata): BuildCandidate =
      BuildCandidate.capture(
          build.classesDirs.map(::File),
          build.resourcesDir.takeIf { it.isNotEmpty() }?.let(::File),
          captureCache,
          build.runtimeClasspath.map(::File),
      )

  /**
   * Makes [sent] the confirmed baseline, which was [capture]d before the server got its files. Call
   * it when a full swap succeeded.
   *
   * When the output is another one by now, something has compiled in the meantime (an IDE does),
   * and which of the two the server loaded is anybody's guess. Then the baseline is dropped: the
   * next rebuild swaps, which is always safe.
   */
  fun confirmFullSwap(baseline: BaselineTracker, sent: BuildCandidate, build: ProjectMetadata) {
    if (sent.isSameBuildAs(capture(build))) baseline.confirmFullSwap(sent) else baseline.reset()
  }

  /** What the banner should say. Asks the live server, so call it after the handshake. */
  fun bannerState(companion: CompanionLink): InstantBanner =
      when {
        !enabled -> InstantBanner.Disabled
        companion.capability == RedefineCapability.NONE ->
            InstantBanner.Unavailable("no agent in the server JVM")
        else -> InstantBanner.Armed
      }
}
