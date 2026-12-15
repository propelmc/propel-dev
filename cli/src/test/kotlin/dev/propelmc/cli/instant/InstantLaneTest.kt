package dev.propelmc.cli.instant

import dev.propelmc.cli.gradle.ProjectMetadata
import dev.propelmc.cli.ipc.InstantSwapReport
import dev.propelmc.cli.ipc.InstantSwapStatus
import dev.propelmc.cli.ipc.InstantWaitResult
import dev.propelmc.cli.testing.BytecodeFixtures
import dev.propelmc.cli.testing.BytecodeFixtures.MethodSpec
import dev.propelmc.cli.testing.FakeCompanionLink
import dev.propelmc.cli.testing.FakeGradleBridge
import dev.propelmc.cli.ui.RecordingTerminal
import dev.propelmc.cli.ui.TerminalUI
import dev.propelmc.cli.ui.TerminalUI.PhaseEnd
import java.io.File
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/**
 * Drives [InstantLane.attempt] with all-fake collaborators and real class files on disk: the
 * patched path (compile → classify → send → confirm, no jar build), the escalation ladder with
 * named reasons (unsafe, capability shortfall, preconditions), the no-change path, baseline
 * bookkeeping, and what [InstantLane.runOrEscalate] tells the user and the game.
 */
class InstantLaneTest {

  @TempDir lateinit var tempDir: File

  private fun classesDir(): File = File(tempDir, "build/classes/java/main").apply { mkdirs() }

  private fun writeClass(fqcn: String, bytes: ByteArray) {
    BytecodeFixtures.writeClassFile(classesDir(), fqcn, bytes)
  }

  private fun metadata(): ProjectMetadata =
      ProjectMetadata(
          jarPath = "build/libs/test.jar",
          paperApiVersion = "1.21.4",
          mainClass = "com.example.MainPlugin",
          pluginName = "TestPlugin",
          projectDir = tempDir.absolutePath,
          version = "1.0.0",
          classesDir = classesDir().absolutePath,
          classesDirs = listOf(classesDir().absolutePath),
          resourcesDir = "",
      )

  private inner class Setup(
      enabled: Boolean,
      val metadata: ProjectMetadata,
      capability: RedefineCapability,
  ) {
    val terminal = RecordingTerminal()
    val ui = TerminalUI(terminal)
    val gradle = FakeGradleBridge(tempDir, ui)
    val server = FakeCompanionLink(capability)
    val baseline = BaselineTracker()
    var fastMetadata: ProjectMetadata? = metadata
    val lane = InstantLane(gradle, ui, enabled) { fastMetadata }
  }

  private fun setup(
      instantEnabled: Boolean = true,
      capability: RedefineCapability = RedefineCapability.BODY_ONLY,
      metadata: ProjectMetadata = metadata(),
  ) = Setup(instantEnabled, metadata, capability)

  private fun bodyV(v: Int): ByteArray =
      BytecodeFixtures.generateClass(
          name = "com/example/Logic",
          methods = listOf(MethodSpec("tick", body = BytecodeFixtures.bodyReturning(v))),
      )

  /** Seeds the baseline from what's currently on disk (the moment a full swap is confirmed). */
  private fun seed(setup: Setup) {
    setup.lane.confirmFullSwap(setup.baseline)
    check(setup.baseline.confirmed() != null)
  }

  private fun attempt(setup: Setup): InstantOutcome {
    lateinit var outcome: InstantOutcome
    setup.ui.phase {
      outcome = setup.lane.attempt(setup.server, setup.metadata, setup.baseline)
      PhaseEnd.None
    }
    return outcome
  }

  private fun run(setup: Setup): PhaseEnd? {
    var end: PhaseEnd? = null
    setup.ui.phase {
      end =
          setup.lane.runOrEscalate(
              setup.server,
              setup.metadata,
              setup.baseline,
              System.currentTimeMillis(),
              "swapping the server",
          )
      PhaseEnd.None
    }
    return end
  }

  // ── Patched path ────────────────────────────────────────────────────

  @Test
  fun `a body-only change compiles, patches, confirms the baseline, and skips the jar build`() {
    val setup = setup()
    writeClass("com.example.Logic", bodyV(1))
    seed(setup)
    writeClass("com.example.Logic", bodyV(2))

    val outcome = attempt(setup)

    val patched = assertInstanceOf(InstantOutcome.Patched::class.java, outcome)
    assertEquals(1, patched.patchedCount)
    val swap = setup.server.swaps.single()
    assertEquals("com.example.Logic", swap.classes.single().fqcn)
    assertEquals(
        BuildCandidate.crc32(bodyV(1)),
        swap.classes.single().expectedCrc32,
        "the patch must carry the baseline's CRC for companion verification",
    )
    assertTrue(
        setup.baseline.confirmed()!!.classes.getValue("com.example.Logic").contentEquals(bodyV(2)),
        "a confirmed patch must advance the baseline",
    )
    assertTrue(setup.gradle.calls.contains("compileOnly"))
    assertFalse(
        setup.gradle.calls.contains("build"),
        "the patched path must never pay for a jar build",
    )
  }

  @Test
  fun `the baseline advances only for classes the companion reported applied`() {
    // The companion can legitimately skip a class it was asked to handle. Advancing for everything
    // requested would leave the CLI vouching for bytes the server never took — and because the
    // baseline is what the next classification diffs against, that error is permanent.
    val setup = setup()
    writeClass("com.example.Logic", bodyV(1))
    seed(setup)
    writeClass("com.example.Logic", bodyV(2))
    setup.server.answer = { request ->
      InstantWaitResult.Answered(
          InstantSwapReport(
              requestId = request.requestId,
              status = InstantSwapStatus.OK,
              patched = 0,
              appliedClasses = emptyList(),
          )
      )
    }

    attempt(setup)

    assertTrue(
        setup.baseline.confirmed()!!.classes.getValue("com.example.Logic").contentEquals(bodyV(1)),
        "a class the companion did not report applied must stay at its old baseline bytes",
    )
  }

  @Test
  fun `an unavailable companion connection escalates instead of patching`() {
    val setup = setup()
    writeClass("com.example.Logic", bodyV(1))
    seed(setup)
    writeClass("com.example.Logic", bodyV(2))
    setup.server.acceptsSwaps = false

    val outcome = attempt(setup)

    val escalate = assertInstanceOf(InstantOutcome.Escalate::class.java, outcome)
    assertTrue(escalate.reason.contains("companion connection"), escalate.reason)
  }

  @Test
  fun `confirmFullSwap without build metadata unseeds the baseline rather than keeping a stale one`() {
    val setup = setup()
    writeClass("com.example.Logic", bodyV(1))
    seed(setup)

    // The session reports a successful full swap, but metadata is unavailable this time — so we
    // cannot capture what the server just loaded. Keeping the previous baseline would vouch for
    // the build before the one now running.
    setup.fastMetadata = null
    setup.lane.confirmFullSwap(setup.baseline)

    assertNull(
        setup.baseline.confirmed(),
        "an unconfirmable swap must drop to unseeded — the safe direction is refusing to patch",
    )
  }

  @Test
  fun `an identical rebuild reports no change and sends nothing`() {
    val setup = setup()
    writeClass("com.example.Logic", bodyV(1))
    seed(setup)

    val outcome = attempt(setup)

    assertInstanceOf(InstantOutcome.NoChange::class.java, outcome)
    assertTrue(setup.server.swaps.isEmpty())
  }

  // ── Escalations ─────────────────────────────────────────────────────

  @Test
  fun `an unsafe change escalates with the classifier's named reason`() {
    val setup = setup()
    writeClass("com.example.Logic", bodyV(1))
    seed(setup)
    writeClass(
        "com.example.Logic",
        BytecodeFixtures.generateClass(
            name = "com/example/Logic",
            fields = listOf(Triple(org.objectweb.asm.Opcodes.ACC_PRIVATE, "speed", "I")),
            methods = listOf(MethodSpec("tick", body = BytecodeFixtures.bodyReturning(1))),
        ),
    )

    val outcome = attempt(setup)

    val escalate = assertInstanceOf(InstantOutcome.Escalate::class.java, outcome)
    assertTrue(escalate.reason.contains("field speed"), escalate.reason)
    assertTrue(setup.server.swaps.isEmpty())
  }

  @Test
  fun `an added method escalates naming the method`() {
    val setup = setup()
    writeClass("com.example.Logic", bodyV(1))
    seed(setup)
    writeClass(
        "com.example.Logic",
        BytecodeFixtures.generateClass(
            name = "com/example/Logic",
            methods =
                listOf(
                    MethodSpec("tick", body = BytecodeFixtures.bodyReturning(1)),
                    MethodSpec("helper"),
                ),
        ),
    )

    val outcome = attempt(setup)

    val escalate = assertInstanceOf(InstantOutcome.Escalate::class.java, outcome)
    assertTrue(escalate.reason.contains("method helper added"), escalate.reason)
    assertTrue(setup.server.swaps.isEmpty())
  }

  @Test
  fun `instant disabled falls through silently after the compile`() {
    val setup = setup(instantEnabled = false)
    writeClass("com.example.Logic", bodyV(1))
    seed(setup)

    val outcome = attempt(setup)

    // Disabled, not a nameless Escalate: a switched-off lane must not nag every rebuild.
    assertInstanceOf(InstantOutcome.Disabled::class.java, outcome)
    assertTrue(setup.gradle.calls.contains("compileOnly"))
  }

  @Test
  fun `a stopped server, a missing baseline, and a NONE capability each escalate with a reason`() {
    val down = setup()
    writeClass("com.example.Logic", bodyV(1))
    seed(down)
    down.server.isConnected = false
    assertTrue(
        assertInstanceOf(InstantOutcome.Escalate::class.java, attempt(down))
            .reason
            .contains("server not running")
    )

    val unseeded = setup()
    assertTrue(
        assertInstanceOf(InstantOutcome.Escalate::class.java, attempt(unseeded))
            .reason
            .contains("baseline")
    )

    val incapable = setup(capability = RedefineCapability.NONE)
    writeClass("com.example.Logic", bodyV(1))
    seed(incapable)
    assertTrue(
        assertInstanceOf(InstantOutcome.Escalate::class.java, attempt(incapable))
            .reason
            .contains("capability")
    )
  }

  @Test
  fun `empty class-output dirs escalate before classification`() {
    val bare = metadata().copy(classesDir = "", classesDirs = emptyList())
    val setup = setup(metadata = bare)
    seed(setup)

    val escalate = assertInstanceOf(InstantOutcome.Escalate::class.java, attempt(setup))
    assertTrue(escalate.reason.contains("no class output dirs"), escalate.reason)
  }

  @Test
  fun `a report without a recognizable status escalates as not applied`() {
    // A status outside the enum (a newer companion, a corrupted line) decodes to null. That must
    // read as not-applied — resolving it as success would advance the baseline on nothing.
    val setup = setup()
    writeClass("com.example.Logic", bodyV(1))
    seed(setup)
    writeClass("com.example.Logic", bodyV(2))
    setup.server.answer = { request ->
      InstantWaitResult.Answered(InstantSwapReport(requestId = request.requestId, status = null))
    }

    val escalate = assertInstanceOf(InstantOutcome.Escalate::class.java, attempt(setup))
    assertTrue(escalate.reason.contains("patch not applied"), escalate.reason)
    assertTrue(
        setup.baseline.confirmed()!!.classes.getValue("com.example.Logic").contentEquals(bodyV(1)),
        "an unrecognizable answer must not advance the baseline",
    )
  }

  @Test
  fun `a refused report escalates with the companion's reason and never advances the baseline`() {
    val setup = setup()
    writeClass("com.example.Logic", bodyV(1))
    seed(setup)
    writeClass("com.example.Logic", bodyV(2))
    setup.server.answer = { request ->
      InstantWaitResult.Answered(
          InstantSwapReport(
              requestId = request.requestId,
              status = InstantSwapStatus.REFUSED,
              reason = "baseline drift on com.example.Logic",
          )
      )
    }

    val outcome = attempt(setup)

    val escalate = assertInstanceOf(InstantOutcome.Escalate::class.java, outcome)
    assertTrue(escalate.reason.contains("baseline drift"), escalate.reason)
    assertTrue(
        setup.baseline.confirmed()!!.classes.getValue("com.example.Logic").contentEquals(bodyV(1)),
        "an unconfirmed patch must not advance the baseline",
    )
  }

  @Test
  fun `a failed report escalates with the companion's reason`() {
    val setup = setup()
    writeClass("com.example.Logic", bodyV(1))
    seed(setup)
    writeClass("com.example.Logic", bodyV(2))
    setup.server.answer = { request ->
      InstantWaitResult.Answered(
          InstantSwapReport(
              requestId = request.requestId,
              status = InstantSwapStatus.FAILED,
              reason = "JVM rejected redefinition: VerifyError",
          )
      )
    }

    val escalate = assertInstanceOf(InstantOutcome.Escalate::class.java, attempt(setup))
    assertTrue(escalate.reason.contains("JVM rejected"), escalate.reason)
  }

  @Test
  fun `a report timeout escalates rather than hanging the rebuild`() {
    val setup = setup()
    writeClass("com.example.Logic", bodyV(1))
    seed(setup)
    writeClass("com.example.Logic", bodyV(2))
    setup.server.answer = { InstantWaitResult.TimedOut }

    val escalate = assertInstanceOf(InstantOutcome.Escalate::class.java, attempt(setup))
    assertTrue(escalate.reason.contains("no patch answer"), escalate.reason)
    assertTrue(
        setup.baseline.confirmed()!!.classes.getValue("com.example.Logic").contentEquals(bodyV(1)),
        "an unanswered patch must not advance the baseline",
    )
  }

  @Test
  fun `a server exit during the patch escalates with the exit named`() {
    val setup = setup()
    writeClass("com.example.Logic", bodyV(1))
    seed(setup)
    writeClass("com.example.Logic", bodyV(2))
    setup.server.answer = { InstantWaitResult.ServerExited }

    val escalate = assertInstanceOf(InstantOutcome.Escalate::class.java, attempt(setup))
    assertTrue(escalate.reason.contains("server exited"), escalate.reason)
  }

  @Test
  fun `a compile failure ends the attempt as CompileFailed`() {
    val setup = setup()
    writeClass("com.example.Logic", bodyV(1))
    seed(setup)
    setup.gradle.nextBuildResult = false

    assertInstanceOf(InstantOutcome.CompileFailed::class.java, attempt(setup))
    assertTrue(setup.terminal.writes.any { it.contains("Build failed") })
  }

  // ── Capability banner ───────────────────────────────────────────────

  @Test
  fun `the banner state distinguishes armed, switched off, and could not arm`() {
    val armed = setup()
    assertEquals(InstantBanner.Armed, armed.lane.bannerState(armed.server))

    // Off because the user asked for it — nothing to report back to them.
    val disabled = setup(instantEnabled = false)
    assertEquals(InstantBanner.Disabled, disabled.lane.bannerState(disabled.server))

    // On, but the live server can't patch: the one instant state nobody chose, so it must be
    // named rather than silently collapsing into "no + instant suffix".
    val none = setup(capability = RedefineCapability.NONE)
    assertEquals(
        InstantBanner.Unavailable("no agent in the server JVM"),
        none.lane.bannerState(none.server),
    )
  }

  @Test
  fun `unknown build paths escalate, naming the metadata`() {
    val setup = setup()
    writeClass("com.example.Logic", bodyV(1))
    seed(setup)
    setup.fastMetadata = null

    val escalate = assertInstanceOf(InstantOutcome.Escalate::class.java, attempt(setup))
    assertEquals("build metadata unavailable", escalate.reason)
  }

  // ── runOrEscalate ───────────────────────────────────────────────────

  @Test
  fun `a patch ends the rebuild and tells the game it is ready`() {
    val setup = setup()
    writeClass("com.example.Logic", bodyV(1))
    seed(setup)
    writeClass("com.example.Logic", bodyV(2))

    assertEquals(PhaseEnd.Watching, run(setup))
    assertTrue(setup.terminal.writes.any { it.contains("Patched 1 class (instant)") })
    assertEquals(listOf("building", "ready"), setup.server.statuses)
  }

  @Test
  fun `a rebuild that changed nothing ends without a swap`() {
    val setup = setup()
    writeClass("com.example.Logic", bodyV(1))
    seed(setup)

    assertEquals(PhaseEnd.Watching, run(setup))
    assertTrue(setup.terminal.writes.any { it.contains("No code changes") })
    assertEquals(listOf("building", "ready"), setup.server.statuses)
  }

  @Test
  fun `a failed compile waits for the next save and tells the game`() {
    val setup = setup()
    setup.gradle.nextBuildResult = false

    assertEquals(PhaseEnd.Waiting, run(setup))
    assertEquals(listOf("building", "error: Build failed"), setup.server.statuses)
  }

  @Test
  fun `an escalation leaves the rebuild to the caller and says why`() {
    val setup = setup()

    assertNull(run(setup))
    assertTrue(
        setup.terminal.writes.any { it.contains("no confirmed baseline yet — swapping the server") }
    )
    assertEquals(listOf("building"), setup.server.statuses, "the swap reports readiness itself")
  }

  @Test
  fun `a lane that is switched off leaves the rebuild to the caller in silence`() {
    val setup = setup(instantEnabled = false)

    assertNull(run(setup))
    assertFalse(setup.terminal.writes.any { it.contains("Instant:") })
  }
}
