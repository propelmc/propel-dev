package dev.propelmc.cli.commands

import dev.propelmc.cli.config.PropelTomlReader
import dev.propelmc.cli.config.RequestedMode
import dev.propelmc.cli.server.DevCache
import dev.propelmc.cli.session.SessionLimits
import dev.propelmc.cli.session.SessionServices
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

  private fun endedByCtrlC(limits: SessionLimits = this.limits): Int? {
    val recipe = PropelTomlReader.readProject(project)
    val options = DevOptions(project, recipe, RequestedMode.AUTO, false, true, null, 0)
    val services =
        SessionServices(gradle, { host.client() }, embedded, limits, DevCache(cacheDir), tuning)
    val prompts = InteractivePrompts(RecordingTerminal(isTty = false))
    round(WATCHING) {
      worker = Thread { runSession(options, ui, prompts, services, ends::add) }.apply { start() }
    }
    Signal.raise(interrupt)
    return ends.poll(patienceMs, TimeUnit.MILLISECONDS)
  }

  @Test
  fun `Ctrl-C is how a session ends, so that is no failure`() {
    assertEquals(0, endedByCtrlC())

    assertSaid("Server stopped")
  }

  @Test
  fun `but one that cannot save the world in time is`() {
    val inNoTime = SessionLimits(shutdownMs = 0, lastKillMs = 100)

    assertEquals(EXIT_CANCELLED, endedByCtrlC(inNoTime))
  }
}
