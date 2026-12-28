package dev.propelmc.cli.session

import dev.propelmc.cli.commands.CommandFailed
import dev.propelmc.cli.gradle.MetadataResult
import dev.propelmc.cli.propel.PropelUnreachableException
import dev.propelmc.cli.testing.FakeCompanion
import dev.propelmc.cli.testing.FakePropelHost
import dev.propelmc.cli.testing.FakePropelHost.Problem
import dev.propelmc.cli.testing.SessionTestBase
import dev.propelmc.cli.testing.freePort
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Whole sessions, from the first build to the last save. */
internal class PropelDevSessionTest : SessionTestBase() {

  // ── Start ───────────────────────────────────────────────────────────

  @Test
  fun `a cold start builds the base, loads the plugin and says where to play`() {
    val running = beginAndWatch()
    assertEquals(
        listOf(
            "built snp_1",
            "spawn snp_1",
            "pushFiles",
            "generate",
            "load",
            "deployComplete",
            "status ready",
        ),
        host.events.toList(),
    )
    assertEquals(listOf("metadataFast"), gradle.calls.toList())
    val server = host.live!!
    val metadata = server.metadata!!
    assertEquals("world", metadata.get("dev_world").asString)
    assertTrue(metadata.get("deploy_pending").asBoolean)
    assertTrue(serverHas().keys.any { it.startsWith("build/classes/0/com/example/shop/Shop") })
    for (text in
        listOf(
            "Snapshot built",
            "Shop loaded",
            "Join:  127.0.0.1:${server.gamePort.localPort}",
            "dynamic + instant",
            "s + Enter",
        )) assertSaid(text)
    running.stop()
    assertNull(running.failure)
  }

  @Test
  fun `the session token is in no recipe, file or line of output`() {
    beginAndWatch()
    val token = host.live!!.token!!
    assertTrue(token.length >= 64)
    assertTrue(host.recipes.none { token in it })
    assertNotSaid(token)
    assertTrue(project.walk().filter { it.isFile }.none { token in it.readText() })
  }

  @Test
  fun `a project without a recipe gets the one its Paper API asks for`() {
    file("propel.toml").delete()
    EulaRecord.accept(project)
    beginAndWatch()
    assertTrue("paper@26.3" in host.recipes.single(), host.recipes.single())
    assertFalse(file("propel.toml").exists(), "the session writes no recipe of its own")
  }

  @Test
  fun `the second session finds the snapshot, and the world the first one left`() {
    val first = beginAndWatch()
    serverWith("world/region/r.0.0.mca", "a house")
    serverWith("plugins/Shop/config.yml", "edited in the game")
    first.stop()
    host.events.clear()

    beginAndWatch()
    assertEquals("spawn snp_1", host.events.first(), "it knows the snapshot by its id")
    assertSaid("Snapshot found")
    assertTrue("refresh" in host.events, host.events.toString())
    assertEquals("a house", serverHas()["world/region/r.0.0.mca"])
    assertEquals("edited in the game", serverHas()["plugins/Shop/config.yml"])
  }

  @Test
  fun `--fresh-world starts over, once`() {
    beginAndWatch().also { serverWith("world/region/r.0.0.mca", "a house") }.stop()
    beginAndWatch(freshWorld = true)
    assertEquals("generated", serverHas()["world/level.dat"])
    assertFalse("world/region/r.0.0.mca" in serverHas())
    serverWith("world/region/r.0.0.mca", "another house")
    round(WATCHING) { save(1, "added") }
    assertEquals("another house", serverHas()["world/region/r.0.0.mca"])
  }

  @Test
  fun `--fresh-world is for the first build, and one that fails keeps the world`() {
    beginAndWatch().also { serverWith("world/region/r.0.0.mca", "a house") }.stop()
    gradle.compiles = false
    round(WAITING) { begin(freshWorld = true) }
    assertSaid("The world was kept. r + Enter or")
    gradle.compiles = true
    round(WATCHING) { save(1, "fixed") }
    assertEquals("a house", serverHas()["world/region/r.0.0.mca"])
  }

  @Test
  fun `a seed world is copied, and the developer hears when it has changed since`() {
    write("propel.toml", RECIPE + "[world]\npath = \"seed\"\n")
    write("seed/level.dat", "a seed")
    beginAndWatch().stop()
    assertSaid("copied from")
    assertEquals("a seed", file(".propel").walk().first { it.name == "level.dat" }.readText())
    write("other/level.dat", "another seed")
    write("propel.toml", RECIPE + "[world]\npath = \"other\"\n")
    beginAndWatch()
    assertSaid("Seed world in propel.toml changed")
    assertEquals("a seed", serverHas()["world/level.dat"])
    round(WATCHING) { press('r') }
    assertEquals("another seed", serverHas()["world/level.dat"])
  }

  @Test
  fun `--port is where players join, whichever server is behind it`() {
    val port = freePort()
    beginAndWatch(port = port)
    assertSaid("127.0.0.1:$port")
    round(WATCHING) { save(1, "added") }
    Socket("127.0.0.1", port).use { player ->
      host.live!!.gamePort.accept().use { server ->
        server.getOutputStream().write(7)
        assertEquals(7, player.getInputStream().read())
      }
    }
  }

  @Test
  fun `the port that propel_toml has is where they join, too, and --port wins over it`() {
    val (kept, typed) = freePort() to freePort()
    write("propel.toml", "$RECIPE[dev]\nport = $kept\n")
    beginAndWatch().stop()
    assertSaid("127.0.0.1:$kept")
    beginAndWatch(port = typed)
    val session = checkNotNull(SessionRecord.read(project))
    assertEquals("127.0.0.1:$typed", session.address)
    assertEquals("$typed", session.options?.get("--port"))
  }

  @Test
  fun `where another checkout has the port of propel_toml, Propel picks one`() {
    ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { taken ->
      val port = taken.localPort
      write("propel.toml", "$RECIPE[dev]\nport = $port\n")
      beginAndWatch()
      assertSaid("Port $port cannot be used: Address already in use. Propel picks another one")
      val session = checkNotNull(SessionRecord.read(project))
      assertTrue(session.address != null && session.address != "127.0.0.1:$port", "$session")
      assertEquals(null, session.options?.get("--port"), "nobody is told that it has that")
    }
  }

  @Test
  fun `whoever asks for the port of propel_toml gets the session that has it`() {
    val port = freePort()
    write("propel.toml", "$RECIPE[dev]\nport = $port\n")
    beginAndWatch()
    val options = SessionRecord.read(project)?.options
    assertEquals(emptyList<String>(), SessionOptions.missing(mapOf("--port" to "$port"), options))
  }

  // ── What cannot begin ───────────────────────────────────────────────

  private fun failureOf(begin: () -> Running): CommandFailed {
    val running = begin()
    running.thread.join(5_000)
    assertEquals(null, host.live, "no server stays behind")
    return running.failure as? CommandFailed ?: throw AssertionError(running.failure)
  }

  @Test
  fun `a project without a plugin is told what one needs`() {
    gradle.nextMetadataFastResult = MetadataResult.NoPlugin
    val failure = failureOf { begin() }
    assertEquals("There is no plugin in this project", failure.message)
    assertEquals("not_found", failure.code)
    assertTrue(failure.hints.any { "src/main/resources/plugin.yml" in it })
    assertEquals("close", gradle.calls.last())
  }

  @Test
  fun `an unreachable Propel ends the session with Propel's own words`() {
    val failure = failureOf { begin { throw PropelUnreachableException("Propel is not set up") } }
    assertEquals("Propel is not set up", failure.message)
    assertEquals("daemon_unreachable", failure.code)
    assertTrue(failure.hints.any { "doctor" in it })
  }

  @Test
  fun `a project has one session at a time`() {
    beginAndWatch()
    val second = begin()
    second.thread.join(5_000)
    val refusal = second.failure as CommandFailed
    val address = checkNotNull(SessionRecord.read(project)?.address)
    assertEquals("Another 'propel dev' is running in this project, at $address", refusal.message)
    assertTrue("'propel dev logs -f'" in refusal.hints.single(), "${refusal.hints}")
    assertEquals("in_use", refusal.code)
    assertEquals("in_use", (second.failure as CommandFailed).code)
    assertTrue(host.live!!.isUp, "the first one goes on")
  }

  @Test
  fun `a port that is taken ends the session before anything starts`() {
    ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { taken ->
      val failure = failureOf { begin(port = taken.localPort) }
      assertTrue("Port ${taken.localPort}" in failure.message)
      assertEquals("in_use", failure.code)
    }
    assertTrue(host.events.isEmpty())
  }

  @Test
  fun `a port that Propel itself listens on would lead to itself`() {
    val port = freePort()
    host.alsoForwards = port
    val failure = failureOf { begin(port = port) }
    assertEquals("Port $port is one that Propel uses itself", failure.message)
    assertTrue(failure.hints.any { "--port" in it })
  }

  @Test
  fun `a project that cannot be written to is said so`() {
    write(".propel", "a file where the directory goes")
    assertTrue("Cannot write to .propel" in failureOf { begin() }.message)
    assertTrue(host.events.isEmpty())
  }

  @Test
  fun `without a terminal, it is said once what there is in place of the keys`() {
    round(WATCHING) { begin(isTty = false) }
    assertNotSaid("s + Enter")
    assertSaid("No keys here: 'propel dev reload' takes a fresh server, 'propel dev stop' ends all")
    assertSaid("'propel dev reload --fresh-world' starts the world and all data over")
    val once = timesSaid("No keys here")
    round(WATCHING) { save(1, "added") }
    assertEquals(once, timesSaid("No keys here"))
    running().stop()
  }

  @Test
  fun `one in the background ends when its first round comes to nothing, and later ones do not`() {
    gradle.compiles = false
    val failure = failureOf { begin(isTty = false, inBackground = true) }
    assertEquals("build_failed", failure.code)
    assertEquals(
        "Nothing runs in the background now. Put that right and start it again",
        failure.hints.single(),
    )
    assertNotSaid("No keys here")
    assertFalse(SessionLock.isHeld(project))
    val left = SessionRecord.read(project)
    assertEquals("build_failed", left?.startProblem?.code)
    assertNull(left?.problem)

    gradle.compiles = true
    host.behavior = FakeCompanion.Behavior(loadProblem = "no shop today")
    assertEquals("plugin_failed", failureOf { begin(isTty = false, inBackground = true) }.code)
    assertNull(host.live)
    assertEquals("plugin_failed", SessionRecord.read(project)?.startProblem?.code)

    host.behavior = FakeCompanion.Behavior()
    round(WATCHING) { begin(isTty = false, inBackground = true) }
    assertNull(SessionRecord.read(project)?.startProblem)
    gradle.compiles = false
    round(WAITING) { save(1, "added") }
    assertTrue(SessionLock.isHeld(project))
  }

  /** The watcher only tells of a save once it is over, and "ready" is for all that was saved. */
  @Test
  fun `one in the background is not ready before the last save of its start is on the server`() {
    host.buildGate = CountDownLatch(1)
    begin(isTty = false, debounceMs = 60_000, inBackground = true)
    awaiting("a snapshot") { SessionRecord.read(project)?.doing == "Preparing the snapshot" }
    save(1, "added")
    host.buildGate.countDown()
    awaiting("a session at rest") { SessionRecord.read(project)?.working == false }
    assertSaid("Change detected: src/main/java/Shop.java")
    assertNull(SessionRecord.read(project)?.trouble)
  }

  @Test
  fun `one in the background that nobody could hear of ends`() {
    write(".propel/session.json/in-the-way", "")
    val failure = failureOf { begin(isTty = false, inBackground = true) }
    assertEquals("internal", failure.code)
    assertTrue("Cannot write to .propel: " in failure.message, failure.message)
    assertNotSaid("Build succeeded")

    file(".propel/session.json").deleteRecursively()
    host.buildGate = CountDownLatch(1)
    val session = begin(isTty = false, inBackground = true)
    awaiting("a snapshot") { SessionRecord.read(project)?.doing == "Preparing the snapshot" }
    file(".propel/session.json").delete()
    write(".propel/session.json/in-the-way", "")
    host.buildGate.countDown()
    session.thread.join(patienceMs)
    assertEquals("internal", (session.failure as? CommandFailed)?.code)
    assertNull(host.live)

    round(WATCHING) { begin(isTty = false) } // Its terminal says it all.
    assertSaid("Other commands get no answer from this session")
  }

  @Test
  fun `one in the background that fails after its world has started over says that`() {
    gradle.compiles = false
    failureOf { begin(isTty = false, inBackground = true, freshWorld = true) }
    val build = SessionRecord.read(project)?.startProblem?.lines.orEmpty()
    assertTrue(build.none { "started over" in it }, "$build")
    gradle.compiles = true
    host.behavior = FakeCompanion.Behavior(loadProblem = "no shop today")
    val failure = failureOf { begin(isTty = false, inBackground = true, freshWorld = true) }
    assertTrue("The world was started over" in failure.toJson(), failure.toJson())
    val left = SessionRecord.read(project)?.startProblem?.lines
    assertEquals("The world was started over", left?.last())
  }

  @Test
  fun `why one never was ready is left behind only where nobody may have heard it`() {
    val nowhere = { throw CommandFailed("daemon_unreachable", "nobody there", listOf("Look")) }
    failureOf { begin(isTty = false, propel = nowhere) }
    assertNull(SessionRecord.read(project), "it was said in the terminal")
    failureOf { begin(isTty = false, inBackground = true, propel = nowhere) }
    val problem = RoundProblem("daemon_unreachable", "nobody there", listOf("Look"))
    assertEquals(problem, SessionRecord.read(project)?.startProblem)

    host.buildGate = CountDownLatch(1)
    val running = begin(isTty = false, inBackground = true)
    awaiting("a session") { SessionRecord.read(project)?.doing == "Preparing the snapshot" }
    running.stop()
    assertNull(SessionRecord.read(project), "it was ended")
  }

  /** The first build was fine, and one that a save has begun meanwhile is not. */
  @Test
  fun `one that never was ready can still lose its world, and says both`() {
    host.behavior = FakeCompanion.Behavior(ignores = "pullDelta")
    host.buildGate = CountDownLatch(1)
    val session = begin(isTty = false, inBackground = true)
    awaiting("a snapshot") { SessionRecord.read(project)?.doing == "Preparing the snapshot" }
    gradle.compiles = false
    save(1, "added")
    host.buildGate.countDown()
    session.thread.join(patienceMs)
    assertEquals("build_failed", (session.failure as? CommandFailed)?.code)
    val left = SessionRecord.read(project)
    assertEquals("build_failed", left?.startProblem?.code)
    assertEquals("flush_failed", left?.problem?.code)
  }

  @Test
  fun `the key for the other plugins' data is told where there are any`() {
    val running = beginAndWatch()
    assertNotSaid("d + Enter")
    running.stop()

    host.behavior = FakeCompanion.Behavior(dependencies = listOf("Trains"))
    val another = beginAndWatch()
    assertSaid("d + Enter: new data for Trains")
    another.stop()

    host.behavior = FakeCompanion.Behavior(dependencies = listOf("Trains", "Vault"))
    beginAndWatch()
    assertSaid("d + Enter: new data for the 2 plugins that start with yours")
  }

  // ── Crashes ─────────────────────────────────────────────────────────

  @Test
  fun `a server that crashes is reported, and s starts another`() {
    beginAndWatch()
    serverWith("world/region/r.0.0.mca", "a house")
    round(WATCHING) { save(1, "added") }
    round(WAITING) { host.live!!.end() }
    assertSaid("The server stopped unexpectedly")
    val events = eventsOf { press('s') }
    assertTrue("spawn snp_1" in events && "found snp_1" !in events, events.toString())
    assertEquals("a house", serverHas()["world/region/r.0.0.mca"])
  }

  @Test
  fun `after a crash, a save starts another server as well`() {
    beginAndWatch()
    round(WAITING) { host.live!!.end() }
    round(WATCHING) { save(body = 2) }
    assertTrue(host.live!!.isUp)
  }

  @Test
  fun `lost connections are made again, to the same server`() {
    beginAndWatch()
    val server = host.live!!
    host.dropConnections()
    server.companion!!.dropConnection()
    server.log("[12:00:00 INFO]: still here")
    awaiting("log of the same server") { screen.writes.any { "still here" in it } }
    assertTrue("instantSwap" in eventsOf { save(body = 2) })
    assertEquals(server, host.live)
    assertNotSaid("unexpectedly")
  }

  @Test
  fun `a connection that is lost right before the end is made again for the last save`() {
    val running = beginAndWatch()
    serverWith("world/region/r.0.0.mca", "a house")
    host.live!!.companion!!.dropConnection()
    running.stop()
    assertTrue(project.walk().any { it.name == "r.0.0.mca" && it.readText() == "a house" })
  }

  @Test
  fun `the log of the server is shown, without what the companion says there`() {
    beginAndWatch()
    host.live!!.log("[12:00:00 WARN]: A manual (plugin-induced) save has been detected")
    host.live!!.log("[12:00:00 INFO]: [Shop] 3 shops are open")
    awaiting("line of the log") { screen.writes.any { "3 shops are open" in it } }
    assertNotSaid("plugin-induced")
  }

  @Test
  fun `a Propel that was replaced since is connected to again`() {
    val old = FakePropelHost()
    val clients = ArrayDeque(listOf(old.client(), host.client()))
    old.close()
    round(WATCHING) { begin { clients.removeFirst() } }
    assertTrue(clients.isEmpty())
    assertTrue(host.live!!.isUp)
  }

  @Test
  fun `a Propel that ends takes the server with it, and the session can still be stopped`() {
    val running = beginAndWatch()
    round(WAITING) { host.close() }
    assertSaid("The server stopped unexpectedly")
    round(WAITING) { press('s') }
    running.stop()
    assertNull(running.failure)
  }

  // ── A server that does not come up ──────────────────────────────────

  private fun assertNotStarted(behavior: FakeCompanion.Behavior, why: String) {
    host.behavior = behavior
    round(WAITING) { begin() }
    assertSaid(why)
    assertNull(host.live, "nobody could use it")
    host.behavior = FakeCompanion.Behavior()
    round(WATCHING) { save(1, "added") }
  }

  @Test
  fun `a companion of another version is refused`() =
      assertNotStarted(FakeCompanion.Behavior(protocolVersion = 1), "protocol")

  @Test
  fun `a companion that does not answer is reported`() =
      assertNotStarted(FakeCompanion.Behavior(answersHello = false), "companion does not answer")

  @Test
  fun `a server that does not finish is reported`() =
      assertNotStarted(FakeCompanion.Behavior(neverReady = true), "did not finish starting")

  @Test
  fun `a server without its ports is of no use`() {
    assertNotStarted(
        FakeCompanion.Behavior(hidesGamePort = true),
        "Propel does not forward the game port",
    )
  }

  @Test
  fun `neither is one without the companion's`() {
    assertNotStarted(
        FakeCompanion.Behavior(hidesCompanionPort = true),
        "Propel does not forward the companion's port",
    )
  }

  @Test
  fun `a spawn that Propel refuses is reported`() {
    host.spawnProblem = Problem("capacity_exhausted", "no free slot")
    round(WAITING) { begin() }
    assertSaid("Propel has no room for another server")
  }

  // ── The end ─────────────────────────────────────────────────────────

  @Test
  fun `the end saves the world, ends the server and lets go of Gradle`() {
    val running = beginAndWatch()
    serverWith("world/region/r.0.0.mca", "a house")
    host.events.clear()
    running.stop()
    assertEquals(listOf("status saving", "pullDelta", "kill"), host.events.toList())
    assertEquals(listOf("cancel", "close"), gradle.calls.takeLast(2))
    assertTrue(project.walk().any { it.name == "r.0.0.mca" && it.readText() == "a house" })
    assertNull(host.live)
    assertNull(running.failure)
    running.session.stop()
    assertEquals(1, host.events.count { it == "kill" }, "a second stop changes nothing")
  }

  @Test
  fun `the end does not wait for a server that does not answer`() {
    host.behavior = FakeCompanion.Behavior(ignores = "pullDelta")
    val running = beginAndWatch()
    running.stop()
    assertEquals("kill", host.events.last())
    assertSaid("The server did not save its world")
  }

  @Test
  fun `the end says so when the world did not come back with it`() {
    host.behavior = FakeCompanion.Behavior(pullProblem = "the disk is full")
    val running = beginAndWatch()
    running.stop()
    assertSaid("The world could not be saved: the disk is full")
    assertSaid("What changed in the world since it was last saved is lost")
    assertNull(host.live)
  }

  @Test
  fun `a server that cannot be stopped is a warning`() {
    val running = beginAndWatch()
    host.killProblem = Problem("internal", "it will not go")
    running.stop()
    assertSaid("Could not stop the server: it will not go")
    assertNotSaid("Server stopped")
  }

  @Test
  fun `a load that takes too long is told with all that it may be`() {
    host.behavior = FakeCompanion.Behavior(ignores = "load", dependencies = listOf("Trains"))
    round(WAITING) { begin() }
    assertSaid("Shop, or a plugin that starts with it (Trains), took too long to load")
  }

  @Test
  fun `a stop while the plugin loads waits for nothing`() {
    host.behavior = FakeCompanion.Behavior(ignores = "load")
    val running = begin()
    awaiting("load") { "load" in host.events }
    running.stop()
    assertNull(running.failure)
    assertNull(host.live)
    assertNotSaid("did not load")
  }

  @Test
  fun `a stop that comes before the session does is one`() {
    val session = beginAndWatch().also { it.stop() }.session
    session.stop() // Does not wait for what will never run.
    session.run()
    assertNull(host.live)
  }

  @Test
  fun `what is saved during a round is one more round`() {
    beginAndWatch()
    val building = CountDownLatch(1)
    val saved = CountDownLatch(1)
    gradle.duringBuild = {
      gradle.duringBuild = {}
      building.countDown()
      saved.await()
    }
    val watching = { screen.writes.count { WATCHING in it } }
    val before = watching()
    save(body = 2)
    building.await()
    save(body = 3)
    write("src/main/java/Other.java", "new")
    Thread.sleep(300) // A few looks of the watcher's, which nothing here can see.
    saved.countDown()
    awaiting("second round") { watching() >= before + 2 }
    assertSaid("(+1 more)")
    assertEquals(3, gradle.calls.count { it == "metadataFast" })
  }

  @Test
  fun `a session that is stopped while it builds leaves nothing behind`() {
    host.buildGate = CountDownLatch(1)
    val running = begin()
    awaiting("build") { host.recipes.isNotEmpty() }
    running.stop()
    assertNull(running.failure)
    assertNull(host.live)
    assertNotSaid("✗")
  }

  @Test
  fun `a session that is stopped before it runs does nothing`() {
    val running = beginAndWatch()
    running.stop()
    val calls = gradle.calls.size
    running.session.run()
    assertEquals(calls, gradle.calls.size)
  }

  @Test
  fun `a stop during Gradle's build cancels it`() {
    val building = CountDownLatch(1)
    beginAndWatch().let { running ->
      gradle.duringBuild = {
        building.countDown()
        awaiting("cancel") { "cancel" in gradle.calls }
      }
      save(body = 2)
      building.await()
      running.stop()
    }
    assertNull(host.live)
  }

  @Test
  fun `with -v, each round says what Propel's own words were`() {
    ui.verbose = true
    host.buildProblem = { Problem("capacity_exhausted", "12 MiB short") }
    round(WAITING) { begin() }
    assertSaid("Propel said: 12 MiB short")
    val before = timesSaid("Propel said: 12 MiB short")
    round(WAITING) { save(body = 2) }
    assertTrue(timesSaid("Propel said: 12 MiB short") > before, screen.raw)
  }

  @Test
  fun `the EULA that was accepted on the command line is for the whole session`() {
    val refusing = RECIPE.replace("true", "false")
    write("propel.toml", refusing)
    round(WATCHING) { begin(eula = true) }

    round(WATCHING) { write("propel.toml", refusing + "[server.properties]\npvp = false\n") }

    assertTrue("pvp = false" in host.recipes.last(), host.recipes.last())
  }
}
