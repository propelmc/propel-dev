package dev.propelmc.cli.session

import dev.propelmc.cli.config.RequestedMode
import dev.propelmc.cli.propel.SpawnRequest
import dev.propelmc.cli.testing.FakeCompanion
import dev.propelmc.cli.testing.FakeGradleBridge
import dev.propelmc.cli.testing.FakePropelHost.Problem
import dev.propelmc.cli.testing.SessionTestBase
import java.io.File
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** A session that is killed leaves its server behind, and the next one goes on with that. */
internal class UnsavedServerTest : SessionTestBase() {

  private val unsaved
    get() = file(".propel/${UnsavedServer.FILE}")

  private fun kept(path: String = HOUSE, mode: String = ""): String? =
      file(".propel/${mode}dev-world/$path").takeIf(File::isFile)?.readText()

  /**
   * What is there after a `kill -9` of the session that runs: its server, with a house that nobody
   * has saved, and the word of it.
   */
  private fun kill() {
    val left = unsaved.readText()
    host.killProblem = Problem("internal", "it will not go")
    running().stop()
    host.killProblem = null
    unsaved.writeText(left)
    serverWith(HOUSE, "a house")
    // For a session of its own, as Gradle is, too.
    gradle = FakeGradleBridge(project, ui, nextMetadata = shop)
    host.events.clear()
  }

  @Test
  fun `what nobody has saved is on the next server, in the place of the old one`() {
    beginAndWatch()
    val port = host.live!!.gamePort.localPort
    kill()
    val left = host.live!!

    beginAndWatch()

    assertEquals("a house", kept())
    assertEquals("a house", serverHas()[HOUSE])
    assertFalse(left.isUp)
    assertEquals(port, host.live!!.gamePort.localPort, "whoever plays there stays")
    assertEquals(1, host.servers.count { it.isUp })
    assertSaid("The last session was killed. Its server still runs")
    assertNotSaid("is lost")
  }

  @Test
  fun `so is what a server had that a snapshot was made in, which has the other name`() {
    host.behavior = FakeCompanion.Behavior(dependencies = listOf("Trains"))
    beginAndWatch()
    round(WATCHING) { write("propel.toml", RECIPE + "[server.properties]\npvp = false\n") }
    kill()
    serverWith(TRAIN, "a train")
    beginAndWatch()
    assertEquals("a house", serverHas()[HOUSE])
    assertEquals("a train", serverHas()[TRAIN])
    assertEquals(1, host.servers.count { it.isUp })
  }

  @Test
  fun `and natively, where it goes into the next snapshot`() {
    write("build/libs/shop-1.0.jar", "a jar")
    beginAndWatch(RequestedMode.NATIVE)
    kill()
    beginAndWatch(RequestedMode.NATIVE)
    assertEquals("a house", kept(mode = "native/"))
    val order = host.events.filter { it == "pullDelta" || it.startsWith("built") }
    assertEquals("pullDelta", order.first(), "the snapshot has the world in it")
  }

  @Test
  fun `each mode gets its own world back, also where the next session is in the other`() {
    beginAndWatch()
    kill()
    write("build/libs/shop-1.0.jar", "a jar")
    beginAndWatch(RequestedMode.NATIVE)
    assertEquals("a house", kept())
    assertEquals(null, kept(mode = "native/"))
  }

  @Test
  fun `a build that fails keeps the server, and the end of the session saves its world`() {
    beginAndWatch()
    kill()
    val left = host.live!!
    gradle.compiles = false
    round(WAITING) { begin() }
    assertEquals(left, host.live)
    assertEquals(left.id, SessionRecord.read(project)?.server)

    running().stop()

    assertEquals("a house", kept())
    assertFalse(left.isUp)
    assertFalse(unsaved.exists())
  }

  @Test
  fun `one that is killed again on the way loses nothing either`() {
    beginAndWatch()
    kill()
    gradle.compiles = false
    round(WAITING) { begin() }
    assertTrue(unsaved.exists())
    kill()
    beginAndWatch()
    assertEquals("a house", serverHas()[HOUSE])
  }

  @Test
  fun `a server that is gone is said to be, with what it had`() {
    beginAndWatch()
    kill()
    host.live!!.end()
    beginAndWatch()
    assertSaid("The last session was killed, and its server is gone")
    assertSaid("What changed in the world since it was last saved is lost")
  }

  @Test
  fun `so is one that does not answer, which goes`() {
    beginAndWatch()
    kill()
    val left = host.live!!
    left.companion!!.close()
    beginAndWatch()
    assertSaid("The last session was killed, and its server cannot be used")
    assertFalse(left.isUp)
  }

  @Test
  fun `a server of another project is left alone, whose folder this one is a copy of`() {
    beginAndWatch()
    val other = host.live!!
    val copied = unsaved.readText()
    running().stop()
    val theirs =
        host.client().use {
          it.spawnInstance(
              SpawnRequest(
                  other.snapshot,
                  "dev-0123456789ab-shop",
                  null,
                  1_000,
                  0,
                  replace = false,
              )
          )
        }
    unsaved.writeText(copied.replace(other.id, theirs.id))
    beginAndWatch()
    assertTrue(host.servers.single { it.id == theirs.id }.isUp)
  }

  @Test
  fun `until then, whoever asks for the session hears of the server`() {
    beginAndWatch()
    kill()
    val refusal = assertThrows(NoServerException::class.java) { RunningSession(project).ready() }
    assertTrue("goes on with its server" in refusal.hint, refusal.hint)
    beginAndWatch().stop()
    val later = assertThrows(NoServerException::class.java) { RunningSession(project).ready() }
    assertEquals("Start one there with 'propel dev'", later.hint)
  }

  @Test
  fun `a fresh world is one, whatever the last session had left`() {
    beginAndWatch()
    kill()
    beginAndWatch(freshWorld = true)
    assertEquals(null, serverHas()[HOUSE])
  }

  @Test
  fun `a server is named only as long as it has the plugin and all of the state`() {
    beginAndWatch()
    assertTrue(host.live!!.id in unsaved.readText())
    round(WATCHING) { save(1, "added") }
    assertTrue(host.live!!.id in unsaved.readText())

    host.behavior = FakeCompanion.Behavior(loadProblem = "it throws")
    round(WAITING) { save(1, "added", "broken") }
    assertFalse(unsaved.exists(), "what the server has now is not what is to be kept")

    host.behavior = FakeCompanion.Behavior()
    round(WATCHING) { save(1, "added") }
    running().stop()
    assertFalse(unsaved.exists())
  }

  @Test
  fun `one that says less than all is of no use, which is said`() {
    beginAndWatch().stop()
    for (text in listOf("", "{", "{}", """{"server":"ins_1","mode":"OTHER"}""")) {
      unsaved.writeText(text)
      assertEquals(null, UnsavedServer.Keeper(project).read(), text)
    }
    beginAndWatch()
    assertSaid("The last session was killed, and its server cannot be found")
    assertSaid("What changed in the world since it was last saved is lost")
  }

  @Test
  fun `one that Propel cannot give yet is not given up`() {
    beginAndWatch()
    kill()
    val left = host.live!!
    host.metadataProblem = Problem("busy", "not now", retryable = true)

    round(WAITING) { begin() }
    assertSaid("not now")
    running().stop()

    assertSaid("The server of the last session could not be asked for its world")
    assertTrue(left.isUp && unsaved.exists())
    assertNotSaid("is lost")

    host.metadataProblem = null
    beginAndWatch()
    assertEquals("a house", serverHas()[HOUSE])
  }

  @Test
  fun `one whose plugin was stopped to save it is not taken for one that runs`() {
    write("build/libs/shop-1.0.jar", "a jar")
    beginAndWatch(RequestedMode.NATIVE)
    host.buildProblem = { Problem("internal", "no snapshot") }
    round(WAITING) { save(1, "added") }
    kill()
    host.buildProblem = { null }
    gradle.compiles = false

    round(WAITING) { begin(RequestedMode.NATIVE) }

    assertEquals(null, SessionRecord.read(project)?.server)
  }

  private companion object {
    const val HOUSE = "world/region/r.0.0.mca"
    const val TRAIN = "plugins/Trains/trains.yml"
  }
}
