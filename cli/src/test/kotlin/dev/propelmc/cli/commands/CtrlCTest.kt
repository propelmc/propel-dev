package dev.propelmc.cli.commands

import dev.propelmc.cli.config.PropelTomlReader
import dev.propelmc.cli.config.RequestedMode
import dev.propelmc.cli.server.DevCache
import dev.propelmc.cli.session.SessionLimits
import dev.propelmc.cli.session.SessionServices
import dev.propelmc.cli.testing.FakeCompanion
import dev.propelmc.cli.testing.SessionTestBase
import dev.propelmc.cli.ui.InteractivePrompts
import dev.propelmc.cli.ui.RecordingTerminal
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import sun.misc.Signal
import sun.misc.SignalHandler

/**
 * How `propel dev` ends the program when somebody presses Ctrl-C, which is a SIGINT, or `kill`
 * sends a SIGTERM. [OwnProcessTest] looks at a program that really ends.
 */
internal class CtrlCTest : SessionTestBase() {

  private val interrupt = Signal("INT")
  private val kill = Signal("TERM")
  private val before = mutableMapOf<Signal, SignalHandler>()
  private var worker: Thread? = null

  @BeforeEach
  fun setUpSignals() {
    for (signal in listOf(interrupt, kill)) {
      before[signal] = Signal.handle(signal, SignalHandler.SIG_DFL)
      val isIgnored = before[signal] == SignalHandler.SIG_IGN
      assumeFalse(isIgnored, "whoever started this ignores it, as nohup does")
    }
  }

  @AfterEach
  fun tearDownSignals() {
    before.forEach(Signal::handle)
    worker?.join(patienceMs)
  }

  private fun endedByCtrlC(limits: SessionLimits = this.limits, happens: () -> Unit = {}) =
      endedBy(interrupt, limits, happens)

  /** Sends it to a session that watches, after what [happens] there. */
  private fun endedBy(
      signal: Signal,
      limits: SessionLimits = this.limits,
      happens: () -> Unit = {},
  ): Int? {
    val ends = LinkedBlockingQueue<Int>()
    val recipe = PropelTomlReader.readProject(project)
    val options = DevOptions(project, recipe, RequestedMode.AUTO, false, true, null, 0)
    val services =
        SessionServices(gradle, { host.client() }, embedded, limits, DevCache(cacheDir), tuning)
    val prompts = InteractivePrompts(RecordingTerminal(isTty = false))
    round(WATCHING) {
      worker = Thread { runSession(options, ui, prompts, services, ends::add) }.apply { start() }
    }
    happens()
    Signal.raise(signal)
    // The signal's thread and the session's: whichever is first, the program ends the same.
    val (first, second) = List(2) { ends.poll(patienceMs, TimeUnit.MILLISECONDS) }
    assertEquals(first, second)
    return first
  }

  @Test
  fun `Ctrl-C is how a session ends, so that is no failure`() {
    assertEquals(0, endedByCtrlC())

    assertSaid("Server stopped")
  }

  @Test
  fun `a kill ends one just as well, and has an exit code of its own`() {
    assertEquals(143, endedBy(kill))
    assertSaid("Server stopped")
    host.behavior = FakeCompanion.Behavior(pullProblem = "no room")
    assertEquals(143, endedBy(kill))
    assertSaid("The world could not be saved: no room")
  }

  @Test
  fun `but one that does not end in time is`() {
    val inNoTime = SessionLimits(shutdownMs = 0, lastKillMs = 100)

    assertEquals(ExitCodes.CANCELLED, endedByCtrlC(inNoTime))
  }

  @Test
  fun `and one whose world cannot be put away`() {
    host.behavior = FakeCompanion.Behavior(pullProblem = "no room")

    assertEquals(ExitCodes.CANCELLED, endedByCtrlC())
    assertSaid("The world could not be saved: no room")
  }

  @Test
  fun `and one whose server does not answer any more`() {
    host.behavior = FakeCompanion.Behavior(ignores = "pullDelta")

    assertEquals(ExitCodes.CANCELLED, endedByCtrlC(SessionLimits(finalSaveMs = 100)))
    assertSaid("The server did not save its world")
  }

  @Test
  fun `and one whose server is gone by then`() {
    host.behavior = FakeCompanion.Behavior(diesOn = "pullDelta")

    assertEquals(ExitCodes.CANCELLED, endedByCtrlC())
    assertSaid("The server did not save its world")
  }

  @Test
  fun `and one whose server has crashed, until there is another`() {
    val crash = { round(WAITING) { host.live!!.end() } }

    assertEquals(ExitCodes.CANCELLED, endedByCtrlC(happens = crash))
    assertSaid("What changed in the world since it was last saved is lost")
    val crashAndAnother = {
      crash()
      round(WATCHING) { save(body = 2) }
      host.behavior = FakeCompanion.Behavior(diesOn = "load")
      round(WAITING) {
        save(body = 2, "added")
      } // Its world was saved for the one that is gone now.
    }
    assertEquals(0, endedByCtrlC(happens = crashAndAnother))
  }
}
