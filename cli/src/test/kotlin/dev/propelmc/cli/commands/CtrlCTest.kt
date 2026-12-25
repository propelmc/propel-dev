package dev.propelmc.cli.commands

import dev.propelmc.cli.config.PropelTomlReader
import dev.propelmc.cli.config.RequestedMode
import dev.propelmc.cli.server.DevCache
import dev.propelmc.cli.session.SessionLimits
import dev.propelmc.cli.session.SessionServices
import dev.propelmc.cli.testing.FakeCompanion
import dev.propelmc.cli.testing.SessionTestBase
import dev.propelmc.cli.ui.EXIT_CANCELLED
import dev.propelmc.cli.ui.InteractivePrompts
import dev.propelmc.cli.ui.RecordingTerminal
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import sun.misc.Signal
import sun.misc.SignalHandler

/** How `propel dev` ends the program when somebody presses Ctrl-C, which is a SIGINT. */
internal class CtrlCTest : SessionTestBase() {

  private val interrupt = Signal("INT")
  private lateinit var before: SignalHandler
  private val ends = LinkedBlockingQueue<Int>()
  private var worker: Thread? = null

  @BeforeEach
  fun setUpSignal() {
    before = Signal.handle(interrupt, SignalHandler.SIG_DFL)
    assumeTrue(before != SignalHandler.SIG_IGN, "whoever started this ignores it, as nohup does")
  }

  @AfterEach
  fun tearDownSignal() {
    Signal.handle(interrupt, before)
    worker?.join(patienceMs)
  }

  /** Presses it in a session that watches, after what [happens] there. */
  private fun endedByCtrlC(
      limits: SessionLimits = this.limits,
      happens: () -> Unit = {},
  ): Int? {
    val recipe = PropelTomlReader.readProject(project)
    val options = DevOptions(project, recipe, RequestedMode.AUTO, false, true, null, 0)
    val services =
        SessionServices(gradle, { host.client() }, embedded, limits, DevCache(cacheDir), tuning)
    val prompts = InteractivePrompts(RecordingTerminal(isTty = false))
    round(WATCHING) {
      worker = Thread { runSession(options, ui, prompts, services, ends::add) }.apply { start() }
    }
    happens()
    Signal.raise(interrupt)
    return ends.poll(patienceMs, TimeUnit.MILLISECONDS)
  }

  @Test
  fun `Ctrl-C is how a session ends, so that is no failure`() {
    assertEquals(0, endedByCtrlC())

    assertSaid("Server stopped")
  }

  @Test
  fun `but one that does not end in time is`() {
    val inNoTime = SessionLimits(shutdownMs = 0, lastKillMs = 100)

    assertEquals(EXIT_CANCELLED, endedByCtrlC(inNoTime))
  }

  @Test
  fun `and one whose world cannot be put away`() {
    host.behavior = FakeCompanion.Behavior(pullProblem = "no room")

    assertEquals(EXIT_CANCELLED, endedByCtrlC())
    assertSaid("The world could not be saved: no room")
  }

  @Test
  fun `and one whose server does not answer any more`() {
    host.behavior = FakeCompanion.Behavior(ignores = "pullDelta")

    assertEquals(EXIT_CANCELLED, endedByCtrlC(SessionLimits(finalSaveMs = 100)))
    assertSaid("The server did not save its world")
  }

  @Test
  fun `and one whose server is gone by then`() {
    host.behavior = FakeCompanion.Behavior(diesOn = "pullDelta")

    assertEquals(EXIT_CANCELLED, endedByCtrlC())
    assertSaid("The server did not save its world")
  }

  @Test
  fun `and one whose server has crashed, until there is another`() {
    val crash = { round(WAITING) { host.live!!.end() } }

    assertEquals(EXIT_CANCELLED, endedByCtrlC(happens = crash))
    assertSaid("What changed in the world since the last reload is lost")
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
