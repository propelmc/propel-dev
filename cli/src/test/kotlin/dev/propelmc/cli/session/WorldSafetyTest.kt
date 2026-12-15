package dev.propelmc.cli.session

import dev.propelmc.cli.config.RequestedMode
import dev.propelmc.cli.testing.FakeCompanion
import dev.propelmc.cli.testing.FakePropelHost.Problem
import dev.propelmc.cli.testing.SessionTestBase
import java.io.File
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Nothing that goes wrong on the way to another server costs the developer their world. */
internal class WorldSafetyTest : SessionTestBase() {

  private val changedRecipe = RECIPE + "[server.properties]\npvp = false\n"

  private fun kept(path: String, mode: String = ""): String? =
      file(".propel/${mode}dev-world/$path").takeIf(File::isFile)?.readText()

  // ── Dynamic ─────────────────────────────────────────────────────────

  @Test
  fun `each save has what came since the last one, also in what that one found`() {
    beginAndWatch()
    serverWith("world/region/r.0.0.mca", "a house")
    round(WATCHING) { save(1, "added") }
    serverWith("world/region/r.0.0.mca", "two houses")
    round(WATCHING) { save(1, "added", "more") }
    assertEquals("two houses", serverHas()["world/region/r.0.0.mca"])
    assertEquals("two houses", kept("world/region/r.0.0.mca"))
  }

  @Test
  fun `r without the seed it needs throws nothing away and stops nothing`() {
    write("propel.toml", RECIPE + "[world]\npath = \"seed\"\n")
    write("seed/level.dat", "a seed")
    beginAndWatch()
    val server = host.live
    serverWith("world/region/r.0.0.mca", "a house")
    file("seed").deleteRecursively()

    val events = eventsOf(WAITING) { press('r') }

    assertFalse("pullDelta" in events || "reset" in events, events.toString())
    assertSaid("\"seed\" is not a directory in the project")
    assertSaid("The server goes on as it is")
    assertEquals(server, host.live)
    assertEquals("a seed", kept("world/level.dat"))

    // And nobody starts over later on, unasked.
    write("seed/level.dat", "a seed")
    round(WATCHING) { save(1, "added") }
    assertEquals("a house", serverHas()["world/region/r.0.0.mca"])
  }

  @Test
  fun `a seed that the recipe changes meanwhile is pointed out, and r takes it`() {
    beginAndWatch()
    write("seed/level.dat", "a seed")
    round(WATCHING) { write("propel.toml", RECIPE + "[world]\npath = \"seed\"\n") }
    assertSaid("Seed world in propel.toml changed. r + Enter starts the dev world over from it")
    assertEquals("generated", serverHas()["world/level.dat"])
    round(WATCHING) { press('r') }
    assertEquals("a seed", serverHas()["world/level.dat"])
  }

  @Test
  fun `r with a recipe that does not build throws nothing away`() {
    beginAndWatch()
    serverWith("world/region/r.0.0.mca", "a house")
    round(WATCHING) { save(1, "added") }
    host.buildProblem = { Problem("build_failed", "the server did not start") }
    round(WAITING) { write("propel.toml", changedRecipe) }

    round(WAITING) { press('r') }

    assertEquals("a house", kept("world/region/r.0.0.mca"))
    host.buildProblem = { null }
    round(WATCHING) { save(body = 2) }
    assertEquals("a house", serverHas()["world/region/r.0.0.mca"])
  }

  // ── Native ──────────────────────────────────────────────────────────

  private fun beginNatively(): Running {
    write("build/libs/shop-1.0.jar", "a jar")
    return beginAndWatch(RequestedMode.NATIVE)
  }

  @Test
  fun `natively, a snapshot that does not build leaves a server whose world is still saved`() {
    beginNatively()
    val server = host.live
    serverWith("world/region/r.0.0.mca", "a house")
    host.buildProblem = { Problem("build_failed", "the plugin did not load") }
    round(WAITING) { save(1, "broken") }
    assertSaid("The old server goes on, but without the plugin")
    assertEquals(server, host.live)

    serverWith("world/region/r.0.0.mca", "two houses")
    host.buildProblem = { null }
    // The plugin does not run there any more, so there is nothing to patch.
    val events = eventsOf { save(2, "broken") }
    assertTrue("pullDelta" in events && "instantSwap" !in events, events.toString())
    assertEquals("two houses", kept("world/region/r.0.0.mca", "native/"))
  }

  @Test
  fun `natively, r that gets no server leaves the world on the old one`() {
    beginNatively()
    serverWith("world/region/r.0.0.mca", "a house")
    host.buildProblem = { Problem("build_failed", "the plugin did not load") }
    round(WAITING) { press('r') }
    assertTrue(host.live!!.isUp)

    host.buildProblem = { null }
    round(WATCHING) { press('s') }
    assertEquals("a house", kept("world/region/r.0.0.mca", "native/"))
  }

  @Test
  fun `natively, r starts over`() {
    beginNatively()
    serverWith("world/region/r.0.0.mca", "a house")
    round(WATCHING) { save(1, "added") }
    assertEquals("a house", kept("world/region/r.0.0.mca", "native/"))
    val events = eventsOf { press('r') }
    assertFalse("pullDelta" in events, events.toString())
    assertNull(kept("world/region/r.0.0.mca", "native/"))
  }

  @Test
  fun `natively, a world that cannot be put away keeps its server`() {
    host.behavior = FakeCompanion.Behavior(pullProblem = "the disk is full")
    beginNatively()
    val server = host.live
    val events = eventsOf(WAITING) { save(1, "added") }
    assertFalse(events.any { it.startsWith("built") || it == "kill" }, events.toString())
    assertEquals(server, host.live)
  }

  @Test
  fun `a build that goes on while the jar is made is not taken for what the server runs`() {
    beginNatively()
    gradle.duringPackaging = { compile(2, "added") }
    round(WATCHING) { save(1, "added") }
    gradle.duringPackaging = {}
    val events = eventsOf { save(3, "added") }
    assertFalse("instantSwap" in events, events.toString())
  }
}
