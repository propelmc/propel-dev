package dev.propelmc.cli.instant

import dev.propelmc.cli.gradle.GradleBridge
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
 * fall through to the full swap, and [CompileFailed] ends it as a build failure.
 */
internal sealed class InstantOutcome {
  data class Patched(val patchedCount: Int, val durationMs: Long) : InstantOutcome()

  /** The rebuild changed no bytecode or resource the server could observe. */
  object NoChange : InstantOutcome()

  /** Swap the whole server, and say why: the lane looked and declined to vouch. */
  data class Escalate(val reason: String) : InstantOutcome()

  /** Switched off with `--no-instant`: swap silently, the user knows. */
  object Disabled : InstantOutcome()

  object CompileFailed : InstantOutcome()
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
 * The fast lane in front of the full swap: compile, classify what changed against the build the
 * server is confirmed to run, and when only method bodies changed, patch them into the running
 * server. Anything else escalates with a named reason, at the cost of the one swap it would have
 * taken anyway.
 *
 * [fastMetadata] answers with the build's current paths, or null when they are unknown. Its owner
 * must drop what it cached when a build script changes: a moved classes directory would otherwise
 * be classified against stale paths.
 */
internal class InstantLane(
    private val gradle: GradleBridge,
    private val ui: TerminalUI,
    private val enabled: Boolean,
    private val fastMetadata: () -> ProjectMetadata?,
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

  // An escalated rebuild captures the same output twice: here, and when its swap is confirmed.
  private val captureCache = CaptureCache()

  /**
   * Runs one attempt. Only `classes` is built: a patch never pays for a jar. Prints how the build
   * went; the caller prints the outcome.
   */
  fun attempt(
      companion: CompanionLink,
      metadata: ProjectMetadata,
      baseline: BaselineTracker,
  ): InstantOutcome {
    if (!compile(companion)) return InstantOutcome.CompileFailed
    if (!enabled) return InstantOutcome.Disabled

    val confirmed = baseline.confirmed()
    val build = fastMetadata()
    return when {
      !companion.isConnected -> InstantOutcome.Escalate("server not running")
      confirmed == null -> InstantOutcome.Escalate("no confirmed baseline yet")
      build == null -> InstantOutcome.Escalate("build metadata unavailable")
      build.effectiveClassesDirs.isEmpty() ->
          InstantOutcome.Escalate("no class output dirs in build metadata")
      companion.capability == RedefineCapability.NONE ->
          InstantOutcome.Escalate("server JVM reports no redefine capability")
      else -> {
        val candidate = capture(build)
        val changes = classifier.classify(confirmed, candidate, metadata.mainClass)
        when (changes.requirement) {
          RedefineRequirement.NONE -> InstantOutcome.NoChange
          RedefineRequirement.UNSAFE ->
              InstantOutcome.Escalate(
                  changes.escalations.firstOrNull()?.description ?: "unsafe change"
              )
          RedefineRequirement.BODY_ONLY ->
              patch(companion, metadata.pluginName, baseline, candidate, changes)
        }
      }
    }
  }

  /**
   * The compile step, with its broadcast and its success or failure line. Also for the rebuilds
   * that skip the lane, so that they cannot report differently.
   */
  fun compile(companion: CompanionLink): Boolean {
    companion.sendStatus(CompanionWire.STATE_BUILDING)
    val start = System.currentTimeMillis()
    val succeeded = gradle.compileOnly()
    val duration = formatDurationMs(System.currentTimeMillis() - start)
    if (succeeded) {
      ui.success("Build succeeded", duration)
    } else {
      ui.error("Build failed", duration)
      companion.sendStatus(CompanionWire.STATE_ERROR, message = "Build failed")
    }
    return succeeded
  }

  /**
   * One [attempt] and its report: how the phase ended when the lane handled the rebuild, or null
   * when the caller must run its full swap, which [fallbackLabel] names.
   */
  fun runOrEscalate(
      companion: CompanionLink,
      metadata: ProjectMetadata,
      baseline: BaselineTracker,
      startedAt: Long,
      fallbackLabel: String,
  ): PhaseEnd? =
      when (val outcome = attempt(companion, metadata, baseline)) {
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
        InstantOutcome.CompileFailed -> PhaseEnd.Waiting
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

  /**
   * Makes the current build output the confirmed baseline. Call it when a full swap succeeded: the
   * moment the server is known to run exactly this build.
   *
   * Without metadata there is no telling what the server loaded, so the baseline is dropped rather
   * than left vouching for the build before: the next rebuild then swaps, which is always safe.
   */
  fun confirmFullSwap(baseline: BaselineTracker) {
    val build = fastMetadata() ?: return baseline.reset()
    baseline.confirmFullSwap(capture(build))
  }

  /** What the banner should say. Asks the live server, so call it after the handshake. */
  fun bannerState(companion: CompanionLink): InstantBanner =
      when {
        !enabled -> InstantBanner.Disabled
        companion.capability == RedefineCapability.NONE ->
            InstantBanner.Unavailable("no agent in the server JVM")
        else -> InstantBanner.Armed
      }

  private fun capture(build: ProjectMetadata): BuildCandidate =
      BuildCandidate.capture(
          build.effectiveClassesDirs.map(::File),
          build.resourcesDir.takeIf { it.isNotEmpty() }?.let(::File),
          captureCache,
      )
}
