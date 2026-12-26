package dev.propelmc.cli.session

import dev.propelmc.cli.config.RequestedMode
import dev.propelmc.cli.testing.FakeCompanion
import dev.propelmc.cli.testing.FakePropelHost
import dev.propelmc.cli.util.TimeLimit
import java.io.File
import java.util.concurrent.CountDownLatch
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.DisabledOnOs
import org.junit.jupiter.api.condition.OS

/** What a reload that is asked for from elsewhere starts over, and what it keeps. */
internal class StartOverTest : AskedSessionTestBase() {

  @Test
  fun `a reload with new data keeps the world, and one with a new world keeps nothing`() {
    beginWithData()
    assertNull(other.now().startedOver)
    val fresh = other.reload(SessionRequest.FRESH_DATA)
    assertEquals("data", fresh.startedOver)
    assertEquals(listOf("Trains"), fresh.startedOverPlugins)
    assertEquals(setOf(HOUSE, SHOP), stateOf() intersect setOf(HOUSE, SHOP, TRAIN))
    serverWith(TRAIN, "another train")
    assertNull(other.reload().startedOver, "that was with the last one")
    assertEquals(setOf(HOUSE, SHOP, TRAIN), stateOf() intersect setOf(HOUSE, SHOP, TRAIN))
    val world = other.reload(SessionRequest.FRESH_WORLD)
    assertEquals("world", world.startedOver)
    assertNull(world.startedOverPlugins)
    assertEquals(emptySet<String>(), stateOf() intersect setOf(HOUSE, SHOP, TRAIN))
    assertEquals(emptyList<String>(), requests())
  }

  @Test
  fun `where no other plugin has data, a reload with new data says so`() {
    beginAndWatch()
    val session = other.reload(SessionRequest.FRESH_DATA)
    assertEquals("data", session.startedOver)
    assertEquals(emptyList<String>(), session.startedOverPlugins)
  }

  @Test
  fun `each reload names only those whose data it started over itself`() {
    beginWithData()
    assertEquals(listOf("Trains"), other.reload(SessionRequest.FRESH_DATA).startedOverPlugins)
    host.behavior = FakeCompanion.Behavior(dependencies = listOf("Vault"))
    other.reload()
    serverWith("plugins/Vault/bank.yml", "kept")
    assertEquals(listOf("Vault"), other.reload(SessionRequest.FRESH_DATA).startedOverPlugins)
  }

  @Test
  fun `of several reloads at once, the one that takes the most away is not lost`() {
    beginWithData()
    val kinds = listOf(SessionRequest.FRESH_WORLD, SessionRequest.RELOAD, SessionRequest.FRESH_DATA)
    val answers = (kinds + kinds).map { meanwhile { reload(it) } }
    for (answer in answers) {
      assertNull(answer.soon().trouble)
      assertNull(answer.soon().kept)
    }
    assertSaid("Starting the world over")
    assertEquals(emptySet<String>(), stateOf() intersect setOf(HOUSE, SHOP, TRAIN))
    assertEquals(emptyList<String>(), requests())
  }

  @Test
  fun `a new world that does not build deletes nothing, and says so`() {
    beginWithData()
    gradle.compiles = false
    for ((request, what) in
        listOf(SessionRequest.FRESH_WORLD to "world", SessionRequest.FRESH_DATA to "data")) {
      val refusal = refusal { other.reload(request) }
      assertEquals("build_failed", refusal.problem.code)
      val said = "The $what was kept: ask again once that is put right"
      assertTrue(refusal.hint.endsWith("ago. $said"), refusal.hint)
      assertEquals(what, other.now().kept)
    }
    gradle.compiles = true
    assertNull(other.reload().kept)
    assertEquals(setOf(HOUSE, SHOP, TRAIN), stateOf() intersect setOf(HOUSE, SHOP, TRAIN))
  }

  /** It would otherwise be gone with a later save, when nobody thinks of it any more. */
  @Test
  fun `a new world that does not build deletes nothing later, either, where no server runs`() {
    beginWithData()
    other.reload()
    round(WAITING) { host.live!!.end() }
    gradle.compiles = false
    val refusal = refusal { other.reload(SessionRequest.FRESH_WORLD) }
    assertEquals(
        "The next save starts another server. " +
            "The world was kept: ask again once that is put right",
        refusal.hint,
    )
    gradle.compiles = true
    round(WATCHING) { save(1, "fixed") }
    assertEquals(setOf(HOUSE, SHOP, TRAIN), stateOf() intersect setOf(HOUSE, SHOP, TRAIN))
  }

  @Test
  fun `what has started over when no server comes is not said to be kept`() {
    beginWithData()
    val fine = host.behavior
    host.behavior = FakeCompanion.Behavior(loadProblem = "no shop today")
    val data = "data" to "The data of Trains"
    for ((request, what) in
        listOf(SessionRequest.FRESH_DATA to data, SessionRequest.FRESH_WORLD to WORLD)) {
      val refusal = refusal { other.reload(request) }
      assertEquals("plugin_failed", refusal.problem.code)
      assertEquals(
          "The next save starts another server. ${what.second} was started over",
          refusal.hint,
      )
      assertEquals(what.first, other.now().startedOver)
      assertNull(other.now().kept)
      host.behavior = fine
      assertNull(other.reload().startedOver)
      serverWith(TRAIN, "another train")
      host.behavior = FakeCompanion.Behavior(loadProblem = "no shop today")
    }
    // A plain one has deleted nothing.
    assertEquals("The next save starts another server", refusal { other.reload() }.hint)
  }

  /** What a reload with a new world says while not all files of the old one can be deleted. */
  private fun withWhatCannotBeDeleted(): String {
    val stuck = file(".propel/dev-world/world/stuck").apply { mkdirs() }
    File(stuck, "r.0.0.mca").writeText("a house")
    stuck.setWritable(false)
    try {
      return refusal { other.reload(SessionRequest.FRESH_WORLD) }.hint
    } finally {
      file(".propel").walk().filter { it.name == "stuck" }.forEach { it.setWritable(true) }
    }
  }

  /** The world is put aside first, and then its files go. */
  @Test
  @DisabledOnOs(OS.WINDOWS, disabledReason = "it has no such permissions")
  fun `where not all of a world could be deleted, it is still there only with its server`() {
    write("propel.toml", "$RECIPE\n[world]\npath = \"seed\"\n")
    write("seed/level.dat", "a seed")
    beginWithData()
    other.reload()
    serverWith("world/level.dat", "played")
    val kept = withWhatCannotBeDeleted()
    assertTrue(kept.endsWith("The world was kept: ask again once that is put right"), kept)
    assertNull(other.reload().kept)
    assertEquals("played", serverHas()["world/level.dat"])

    round(WAITING) { host.live!!.end() }
    val gone = withWhatCannotBeDeleted()
    assertTrue(gone.endsWith("The world was started over"), gone)
    assertNull(other.now().kept)
    other.reload()
    assertEquals("a seed", serverHas()["world/level.dat"])
  }

  @Test
  fun `whoever waits for a new world in a session that ends is told that nobody knows of it`() {
    for (request in listOf(SessionRequest.FRESH_WORLD, SessionRequest.RELOAD)) {
      val gate = CountDownLatch(1)
      beginAndWatch()
      val builds = gradle.calls.count { it == "metadataFast" }
      gradle.duringBuild = { gate.await() }
      val answer = meanwhile { refusal { reload(request) } }
      awaiting("the build") { gradle.calls.count { it == "metadataFast" } > builds }
      other.stop()
      gradle.duringBuild = {}
      val unsure = "Whether the world was started over is not known"
      assertEquals(request == SessionRequest.FRESH_WORLD, unsure in answer.soon().hint)
    }
  }

  // ── For as long as somebody waits ───────────────────────────────────

  @Test
  fun `whoever breaks it off during the build keeps the world`() {
    write("propel.toml", RECIPE + "plugins = [\"build/libs/shop-1.0.jar\"]\n")
    write("build/libs/shop-1.0.jar", "the plugin itself")
    beginWithData()
    val before = host.live?.id
    val gate = CountDownLatch(1)
    gradle.duringBuild = { gate.await() }
    val request = SessionRequest.FRESH_WORLD.leave(project)
    look()
    assertTrue(request.isTaken)
    request.close()
    gate.countDown()
    val session = other.ready()
    assertNotEquals(before, session.server)
    assertEquals("world", session.kept)
    assertSaid("The world was kept, as nobody waited any more")
    assertEquals(setOf(HOUSE, SHOP, TRAIN), stateOf() intersect setOf(HOUSE, SHOP, TRAIN))
    write("build/libs/shop-1.0.jar", "the session's own") // So there is nothing to do.
    assertEquals("world", other.ready().kept)
    assertNull(other.reload().kept)
  }

  /** To save the world comes first, and may take as long as a session is suspended. */
  @Test
  fun `whoever breaks it off while the world is saved keeps the data`() {
    lateinit var request: SessionRequest.Left
    host.behavior =
        FakeCompanion.Behavior(dependencies = listOf("Trains"), duringPull = { request.close() })
    beginAndWatch()
    serverWith(TRAIN, "kept")
    host.events.clear()
    request = SessionRequest.FRESH_DATA.leave(project)
    look()
    val session = other.ready()
    assertEquals("data", session.kept)
    assertEquals(1, host.events.count { it == "pullDelta" }, "it is saved once")
    assertSaid("The data was kept, as nobody waited any more")
    assertTrue(TRAIN in stateOf())
  }

  private fun beginNatively() {
    write("build/libs/shop-1.0.jar", "a jar")
    host.behavior = FakeCompanion.Behavior(dependencies = listOf("Trains"))
    beginAndWatch(RequestedMode.NATIVE)
    live()
    other.reload()
  }

  /** Each of these servers begins with nothing, unlike a real one. */
  private fun live() = listOf(HOUSE, TRAIN).forEach { serverWith(it, "kept") }

  /** The snapshot is made before the old server goes, and takes the longest of all. */
  @Test
  fun `natively, whoever breaks it off while the snapshot is made keeps it as well`() {
    beginNatively()
    for ((asked, what) in
        listOf(SessionRequest.FRESH_WORLD to "world", SessionRequest.FRESH_DATA to "data")) {
      live()
      val before = host.live
      host.buildGate = CountDownLatch(1)
      val request = asked.leave(project)
      look()
      awaiting("a snapshot") { SessionRecord.read(project)?.doing == "Preparing the snapshot" }
      assertEquals(before, host.live)
      request.close()
      host.buildGate.countDown()
      val session = other.ready()
      assertEquals(what, session.kept)
      assertSaid("The $what was kept, as nobody waited any more")
      for (path in listOf("@plugins/Trains/trains.yml", "world/region/r.0.0.mca")) {
        assertEquals("kept", file(".propel/native/dev-world/$path").readText())
      }
      val recipe = host.recipes.last()
      assertTrue(".propel/native/dev-world/world" in recipe && TRAIN in recipe, recipe)
    }
    assertNull(other.reload(SessionRequest.FRESH_WORLD).kept)
    assertFalse(".propel/native" in host.recipes.last(), host.recipes.last())
    assertFalse(file(".propel/native/dev-world/world/region").exists())
  }

  @Test
  fun `natively, a new world that gets no snapshot deletes nothing, and says so`() {
    beginNatively()
    val server = host.live
    host.buildProblem = { FakePropelHost.Problem("build_failed", "no") }
    for ((request, what) in
        listOf(SessionRequest.FRESH_WORLD to "world", SessionRequest.FRESH_DATA to "data")) {
      val refusal = refusal { other.reload(request) }
      assertTrue(refusal.hint.endsWith("The $what was kept: ask again once that is put right"))
      assertEquals(server, host.live)
    }
    host.buildProblem = { null }
    serverWith(HOUSE, "two houses")
    assertNull(other.reload().kept)
    val house = file(".propel/native/dev-world/world/region/r.0.0.mca")
    assertEquals("two houses", house.readText())
  }

  @Test
  fun `one whose time is over has said that it goes on`() {
    beginWithData()
    val gate = CountDownLatch(1)
    gradle.duringBuild = { gate.await() }
    val refusal = refusal { other.reload(SessionRequest.FRESH_WORLD, TimeLimit(300)) }
    assertEquals("timeout", refusal.problem.code)
    gate.countDown()
    assertNull(other.ready().kept)
    assertEquals(emptySet<String>(), stateOf() intersect setOf(HOUSE, SHOP, TRAIN))
  }

  /** The save that puts it right may be faster than the build that fails. */
  @Test
  fun `whoever is still waiting gets the new world with the next build`() {
    beginWithData()
    gradle.compiles = false
    val gate = CountDownLatch(1)
    gradle.duringBuild = { gate.await() }
    val answer = meanwhile { reload(SessionRequest.FRESH_WORLD) }
    awaiting("the build") { gradle.calls.count { it == "metadataFast" } == 2 }
    gradle.duringBuild = { gradle.compiles = true }
    save(2)
    look()
    gate.countDown()
    assertNull(answer.soon().trouble)
    assertSaid("Build failed")
    assertEquals(emptySet<String>(), stateOf() intersect setOf(HOUSE, SHOP, TRAIN))
  }

  /** No time tells: a clock may jump, and a session may be suspended for as long as it likes. */
  @Test
  fun `what nobody waits for counts for nothing, whatever its time`() {
    beginWithData()
    val now = System.currentTimeMillis()
    val old = SessionRequest.FRESH_WORLD.leave(project)
    val day = 86_400_000L
    for (time in listOf(now, now - day, now + day)) {
      write(".propel/session.fresh-world.$time", "").setLastModified(time)
      write(".propel/session.stop.$time", "").setLastModified(time)
    }
    old.close()
    assertNull(other.now().kept)
    assertEquals(emptyList<String>(), requests())
    assertNotSaid("Starting the world over")
    assertTrue(SessionLock.isHeld(project))

    val waiting = SessionRequest.FRESH_WORLD.leave(project)
    file(".propel")
        .listFiles()
        .orEmpty()
        .single { SessionRequest.of(it.name) != null }
        .let { assertTrue(it.setLastModified(now - day)) }
    assertNull(other.ready().kept)
    waiting.close()
    assertEquals(emptySet<String>(), stateOf() intersect setOf(HOUSE, SHOP, TRAIN))
  }

  private companion object {
    val WORLD = "world" to "The world"
  }
}
