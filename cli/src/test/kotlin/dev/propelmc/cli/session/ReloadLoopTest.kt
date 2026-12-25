package dev.propelmc.cli.session

import dev.propelmc.cli.config.RequestedMode
import dev.propelmc.cli.gradle.MetadataResult
import dev.propelmc.cli.ipc.NotRunning
import dev.propelmc.cli.testing.FakeCompanion
import dev.propelmc.cli.testing.FakePropelHost.Problem
import dev.propelmc.cli.testing.SessionTestBase
import dev.propelmc.cli.testing.writeJar
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** How each kind of change gets to the server, and what happens when it does not. */
internal class ReloadLoopTest : SessionTestBase() {

  // ── Tier 1: patch ───────────────────────────────────────────────────

  @Test
  fun `a change of a method body patches the running server`() {
    beginAndWatch()
    val server = host.live
    assertEquals(
        listOf("status building", "instantSwap", "status ready"),
        eventsOf { save(body = 2) },
    )
    assertEquals(server, host.live)
    assertSaid("Change detected: src/main/java/Shop.java")
  }

  @Test
  fun `a save without an effect leaves the server alone`() {
    beginAndWatch()
    val server = host.live
    val events = eventsOf { write("src/main/java/Shop.java", "only a comment") }
    assertFalse("instantSwap" in events || "reset" in events, events.toString())
    assertEquals(server, host.live)
  }

  @Test
  fun `a patch that the server refuses becomes a fresh server`() {
    host.behavior = FakeCompanion.Behavior(swapProblem = "a frame is in the way")
    beginAndWatch()
    val events = eventsOf { save(body = 2) }
    assertTrue(events.indexOf("instantSwap") in 0 until events.indexOf("reset"), events.toString())
    assertEquals("status ready", events.last())
  }

  @Test
  fun `--no-instant takes a fresh server for every change`() {
    beginAndWatch(instant = false)
    val events = eventsOf { save(body = 2) }
    assertTrue("reset" in events && "instantSwap" !in events, events.toString())
    assertNotSaid("+ instant")
  }

  // ── Tier 2: swap ────────────────────────────────────────────────────

  @Test
  fun `a structural change hands the world over to a fresh server`() {
    beginAndWatch()
    serverWith("world/region/r.0.0.mca", "a house")
    serverWith("plugins/Shop/data.yml", "started: 1")
    val events = eventsOf { save(1, "added") }
    val after = events.dropWhile { it != "status saving" }
    assertEquals(
        listOf(
            "status saving",
            "pullDelta",
            "reset",
            "pushFiles",
            "refresh",
            "load",
            "deployComplete",
            "status ready",
        ),
        after,
    )
    assertFalse("instantSwap" in events)
    assertEquals("a house", serverHas()["world/region/r.0.0.mca"])
    assertEquals("started: 1", serverHas()["plugins/Shop/data.yml"])
    assertEquals(host.servers[0].snapshot, host.servers[1].snapshot)
  }

  @Test
  fun `after a swap, the next change of a body is patched again`() {
    beginAndWatch()
    round(WATCHING) { save(1, "added") }
    assertTrue("instantSwap" in eventsOf { save(2, "added") })
    assertEquals(2, host.servers.size)
  }

  @Test
  fun `a world that cannot be put away keeps its server`() {
    host.behavior = FakeCompanion.Behavior(pullProblem = "the disk is full")
    beginAndWatch()
    val server = host.live
    val events = eventsOf(WAITING) { save(1, "added") }
    assertFalse("reset" in events || "kill" in events, events.toString())
    assertEquals(server, host.live)
    assertSaid("The world could not be saved: the disk is full")
    assertSaid("The old server goes on, but without the plugin")
  }

  @Test
  fun `a server that does not answer is replaced without its world`() {
    host.behavior = FakeCompanion.Behavior(ignores = "pullDelta")
    beginAndWatch()
    host.behavior = FakeCompanion.Behavior()
    assertTrue("reset" in eventsOf { save(1, "added") })
    assertSaid("The server did not save its world")
  }

  @Test
  fun `what could not be stored here is named`() {
    host.behavior = FakeCompanion.Behavior(skipped = listOf("plugins/Shop/aux"))
    beginAndWatch()
    round(WATCHING) { save(1, "added") }
    assertSaid("plugins/Shop/aux")
  }

  @Test
  fun `a swap that Propel refuses ends the old server, and the next save starts one`() {
    beginAndWatch()
    serverWith("world/region/r.0.0.mca", "a house")
    host.resetProblem = Problem("vm_crashed", "the restore failed")
    round(WAITING) { save(1, "added") }
    assertSaid("the restore failed")
    assertNull(host.live)
    round(WATCHING) { save(1, "added", "more") }
    assertEquals("a house", serverHas()["world/region/r.0.0.mca"])
  }

  @Test
  fun `a library that changed takes a fresh server, though a patch would do for the rest`() {
    write("libs/money-1.0.jar", "1.0")
    beginAndWatch()
    write("libs/money-1.0.jar", "rebuilt, with a change")
    val events = eventsOf { save(body = 2) }
    assertTrue("reset" in events && "instantSwap" !in events, events.toString())
    assertSaid("the plugin's libraries changed")
    assertEquals("rebuilt, with a change", serverHas()["build/libs/0-money-1.0.jar"])
  }

  @Test
  fun `where Instant cannot work, it is said, and every change takes a fresh server`() {
    host.behavior = FakeCompanion.Behavior(capability = null)
    beginAndWatch()
    assertSaid("Instant is not available")
    assertTrue("reset" in eventsOf { save(body = 2) })
  }

  // ── What a build does to it ─────────────────────────────────────────

  @Test
  fun `a build error leaves the server alone, and the fix goes on from there`() {
    beginAndWatch()
    val server = host.live
    gradle.compiles = false
    eventsOf(WAITING) { write("src/main/java/Shop.java", "not Java") }
    awaiting("word of the error") { "status error" in host.events }
    assertEquals(listOf("status building", "status error"), host.events.toList())
    assertEquals(server, host.live)
    gradle.compiles = true
    assertTrue("instantSwap" in eventsOf { save(body = 2) })
    assertEquals(server, host.live)
  }

  @Test
  fun `a first build that fails waits for the fix`() {
    gradle.nextMetadataFastResult = MetadataResult.TaskFailed()
    round(WAITING) { begin() }
    assertSaid("Build failed")
    assertTrue(host.events.isEmpty())
    gradle.nextMetadataFastResult = null
    round(WATCHING) { save(body = 2) }
    assertTrue(host.live!!.isUp)
  }

  @Test
  fun `a plugin that does not load is reported, and the fix gets a server of its own`() {
    beginAndWatch()
    serverWith("world/region/r.0.0.mca", "a house")
    host.behavior = FakeCompanion.Behavior(loadProblem = "NullPointerException in onEnable")
    val events = eventsOf(WAITING) { save(1, "broken") }
    assertEquals(listOf("load", "status error", "deployFailed"), events.takeLast(3))
    assertSaid("Shop did not load: NullPointerException in onEnable")
    serverWith("world/region/r.0.0.mca", "half loaded")

    host.behavior = FakeCompanion.Behavior()
    // Even one that could be patched: nothing runs there that a patch could be for.
    val fix = eventsOf { save(2, "broken") }
    assertTrue("reset" in fix && "instantSwap" !in fix && "pullDelta" !in fix, fix.toString())
    assertEquals("a house", serverHas()["world/region/r.0.0.mca"])
  }

  @Test
  fun `a world that does not load is reported with the way out`() {
    host.behavior = FakeCompanion.Behavior(worldProblem = "it is from a newer version")
    round(WAITING) { begin() }
    assertSaid("did not load: it is from a newer version")
    assertSaid("r + Enter starts it over")
  }

  @Test
  fun `files that the server does not take are reported`() {
    host.behavior = FakeCompanion.Behavior(pushProblem = "no space")
    round(WAITING) { begin() }
    assertSaid("The server did not take the files: no space")
  }

  @Test
  fun `a plugin that brings the server down is reported, and the fix starts another`() {
    host.behavior = FakeCompanion.Behavior(diesOn = "load")
    round(WAITING) { begin() }
    assertSaid("Shop stopped the server as it loaded")
    host.behavior = FakeCompanion.Behavior()
    round(WATCHING) { save(1, "fixed") }
    assertTrue(host.live!!.isUp)
  }

  @Test
  fun `the plugin may go and come back`() {
    beginAndWatch()
    val server = host.live
    gradle.nextMetadataFastResult = MetadataResult.NoPlugin
    round(WAITING) { write("build.gradle.kts", "// nothing") }
    assertEquals(server, host.live)
    gradle.nextMetadataFastResult = null
    round(WATCHING) { write("build.gradle.kts", "// the plugin again") }
    assertTrue("close" in gradle.calls, "a changed script needs a new connection")
  }

  // ── Keys ────────────────────────────────────────────────────────────

  @Test
  fun `s takes a fresh server with everything that was there`() {
    beginAndWatch()
    serverWith("world/region/r.0.0.mca", "a house")
    val events = eventsOf { press('s') }
    assertTrue("reset" in events && "pullDelta" in events, events.toString())
    assertSaid("Reloading on a fresh server")
    assertEquals("a house", serverHas()["world/region/r.0.0.mca"])
  }

  @Test
  fun `s reports a build error and keeps the server`() {
    beginAndWatch()
    gradle.compiles = false
    val server = host.live
    round(WAITING) { press('s') }
    assertEquals(server, host.live)
  }

  @Test
  fun `r starts the world and the plugin's data over`() {
    beginAndWatch()
    serverWith("world/region/r.0.0.mca", "a house")
    serverWith("plugins/Shop/data.yml", "started: 1")
    val events = eventsOf { press('r') }
    assertTrue("reset" in events && "generate" in events && "pullDelta" !in events, "$events")
    assertEquals(setOf("world/level.dat", "plugins/Shop/config.yml"), stateOf())
    // And only once.
    serverWith("world/region/r.0.0.mca", "a new house")
    round(WATCHING) { save(1, "added") }
    assertEquals("a new house", serverHas()["world/region/r.0.0.mca"])
  }

  private fun stateOf() = serverHas().keys.filterNot { it.startsWith("build/") }.toSet()

  @Test
  fun `r with a build error throws nothing away`() {
    beginAndWatch()
    serverWith("world/region/r.0.0.mca", "a house")
    gradle.compiles = false
    round(WAITING) { press('r') }
    gradle.compiles = true
    round(WATCHING) { save(1, "added") }
    assertEquals("a house", serverHas()["world/region/r.0.0.mca"])
  }

  @Test
  fun `r without a server starts one with a new world`() {
    beginAndWatch()
    serverWith("world/region/r.0.0.mca", "a house")
    round(WATCHING) { save(1, "added") }
    round(WAITING) { host.live!!.end() }
    round(WATCHING) { press('r') }
    assertFalse("world/region/r.0.0.mca" in serverHas())
  }

  // ── The plugins it builds on ────────────────────────────────────────

  private fun beginWithTrains() {
    host.behavior = FakeCompanion.Behavior(dependencies = listOf("Trains"))
    beginAndWatch()
    serverWith("world/region/r.0.0.mca", "a railway")
    serverWith("plugins/Shop/data.yml", "started: 1")
    serverWith("plugins/Trains/trains.yml", "a train")
  }

  private val everything =
      setOf(
          "world/level.dat",
          "world/region/r.0.0.mca",
          "plugins/Shop/config.yml",
          "plugins/Shop/data.yml",
          "plugins/Trains/config.yml",
          "plugins/Trains/trains.yml",
      )

  @Test
  fun `their data comes along to a fresh server, and to one of another snapshot`() {
    beginWithTrains()
    assertTrue("reset" in eventsOf { save(1, "added") })
    assertEquals(everything, stateOf())
    assertTrue("kill" in eventsOf { write("propel.toml", RECIPE + "[vm]\nvcpus = 3\n") })
    assertEquals(everything, stateOf())
    assertEquals("a train", serverHas()["plugins/Trains/trains.yml"])
  }

  @Test
  fun `d starts only their data over, and only once`() {
    beginWithTrains()
    val events = eventsOf { press('d') }
    assertTrue("pullDelta" in events && "reset" in events, "$events")
    assertSaid("New data for the plugins that start with yours")
    assertSaid("Data of Trains starts fresh")
    assertEquals(everything - "plugins/Trains/trains.yml", stateOf())

    serverWith("plugins/Trains/trains.yml", "another train")
    round(WATCHING) { press('s') }
    assertEquals("another train", serverHas()["plugins/Trains/trains.yml"])
  }

  @Test
  fun `r starts their data over with the world`() {
    beginWithTrains()
    round(WATCHING) { press('r') }
    assertEquals(
        setOf("world/level.dat", "plugins/Shop/config.yml", "plugins/Trains/config.yml"),
        stateOf(),
    )
  }

  @Test
  fun `d with a build error throws nothing away`() {
    beginWithTrains()
    gradle.compiles = false
    round(WAITING) { press('d') }
    gradle.compiles = true
    round(WATCHING) { save(1, "added") }
    assertEquals(everything, stateOf())
  }

  @Test
  fun `d without a server starts one with new data`() {
    beginWithTrains()
    round(WATCHING) { press('s') }
    round(WAITING) { host.live!!.end() }
    round(WATCHING) { press('d') }
    assertEquals(everything - "plugins/Trains/trains.yml", stateOf())
  }

  @Test
  fun `d after an r that came to nothing still starts the world over`() {
    beginWithTrains()
    round(WAITING) { host.live!!.end() }
    gradle.compiles = false
    round(WAITING) { press('r') }
    round(WAITING) { press('d') }
    gradle.compiles = true
    round(WATCHING) { save(1, "added") }
    assertEquals(
        setOf("world/level.dat", "plugins/Shop/config.yml", "plugins/Trains/config.yml"),
        stateOf(),
    )
  }

  @Test
  fun `d where the companion does not run leaves what another mode keeps`() {
    write("build/libs/shop-1.0.jar", "a jar")
    write("propel.toml", RECIPE.replace("paper@", "folia@"))
    val kept = write(".propel/native/dev-world/@plugins/Trains/trains.yml", "a train")
    beginAndWatch()
    round(WATCHING) { press('d') }
    assertEquals("a train", kept.readText())
  }

  @Test
  fun `d where there is nothing to start over says so`() {
    beginAndWatch()
    round(WATCHING) { press('d') }
    assertSaid("No other plugin had any data to start over")
  }

  @Test
  fun `one that does not start is named with the way out, which works`() {
    beginWithTrains()
    val problem = "'Trains', which it depends on, did not start"
    val trains = listOf("Trains")
    val trainsFail =
        listOf(
            "[12:00:01 ERROR]: Error occurred while enabling Trains v2 (Is it up to date?)",
            "java.lang.IllegalStateException: no tracks",
        )
    host.behavior =
        FakeCompanion.Behavior(
            dependencies = trains,
            loadProblem = problem,
            failedDependency = "Trains",
            notRunning = listOf(NotRunning("Trains")),
            logged = trainsFail,
        )
    round(WAITING) { press('s') }
    assertSaid("Shop did not load: $problem")
    assertSaid("If its data is the reason, d + Enter starts it over")
    assertSaid("Not running: Trains (IllegalStateException: no tracks)")

    host.behavior = FakeCompanion.Behavior(dependencies = trains)
    round(WATCHING) { press('d') }
    assertEquals(everything - "plugins/Trains/trains.yml", stateOf())
  }

  @Test
  fun `what the recipe copies into their data wins over what the last server left`() {
    write("trains.yml", "from the project")
    write(
        "propel.toml",
        RECIPE + "[[files]]\nsrc = \"trains.yml\"\ndest = \"plugins/Trains/trains.yml\"\n",
    )
    beginWithTrains()
    round(WATCHING) { press('s') }
    assertEquals("from the project", serverHas()["plugins/Trains/trains.yml"])
  }

  @Test
  fun `with if_missing, the server's copy stays until the state starts over`() {
    val place = "plugins/Trains/trains.yml"
    write("trains.yml", "from the project")
    write("propel.toml", RECIPE + copies("trains.yml", place))
    beginWithTrains()
    assertFalse(host.recipes.any { "if_missing" in it }, "which Propel may not know")
    round(WATCHING) { press('s') }
    assertEquals("a train", serverHas()[place])

    round(WATCHING) { write("trains.yml", "another one") }
    assertEquals("a train", serverHas()[place])
    assertSaid("trains.yml is not copied: the server keeps its own $place (if_missing)")
    assertSaid(
        "To start from yours, end the session and delete .propel/dev-world/@plugins/Trains/trains.yml"
    )

    round(WATCHING) { press('d') }
    assertEquals("another one", serverHas()[place])
  }

  @Test
  fun `natively too`() {
    write("build/libs/shop-1.0.jar", "a jar")
    write("config.yml", "from the project")
    write("propel.toml", RECIPE + copies("config.yml", "plugins/Shop/config.yml"))
    beginAndWatch(RequestedMode.NATIVE)
    assertTrue("src = \"config.yml\"" in host.recipes.last(), host.recipes.last())
    serverWith("plugins/Shop/config.yml", "edited in the game")

    round(WATCHING) { write("config.yml", "another one") }
    assertFalse("src = \"config.yml\"" in host.recipes.last(), host.recipes.last())
    assertTrue("@plugins/Shop/config.yml" in host.recipes.last(), host.recipes.last())
    assertSaid("delete .propel/native/dev-world/@plugins/Shop/config.yml")

    round(WATCHING) { press('r') }
    assertTrue("src = \"config.yml\"" in host.recipes.last(), host.recipes.last())
  }

  @Test
  fun `it is also said of a file that the recipe did not have before`() {
    beginWithTrains()
    write("trains.yml", "from the project")
    round(WATCHING) {
      write("propel.toml", RECIPE + copies("trains.yml", "plugins/Trains/trains.yml"))
    }
    assertEquals("a train", serverHas()["plugins/Trains/trains.yml"])
    assertSaid("trains.yml is not copied")
  }

  private fun copies(src: String, dest: String) =
      "[[files]]\nsrc = \"$src\"\ndest = \"$dest\"\nif_missing = true\n"

  @Test
  fun `natively, their data is in the next snapshot, until d`() {
    write("build/libs/shop-1.0.jar", "a jar")
    host.behavior = FakeCompanion.Behavior(dependencies = listOf("Trains"))
    beginAndWatch(RequestedMode.NATIVE)
    serverWith("plugins/Trains/trains.yml", "a train")
    round(WATCHING) { save(1, "added") }
    assertTrue("plugins/Trains/trains.yml" in host.recipes.last(), host.recipes.last())
    round(WATCHING) { press('d') }
    assertFalse("plugins/Trains/" in host.recipes.last(), host.recipes.last())
  }

  // ── Tier 3: another snapshot ────────────────────────────────────────

  @Test
  fun `a changed recipe gets a new snapshot, and the world comes along`() {
    beginAndWatch()
    serverWith("world/region/r.0.0.mca", "a house")
    val events = eventsOf { write("propel.toml", RECIPE + "[server.properties]\npvp = false\n") }
    val order = listOf("built snp_2", "pullDelta", "kill", "spawn snp_2", "load")
    assertEquals(order, events.filter { it in order })
    assertTrue("pvp" in host.recipes.last())
    assertEquals("a house", serverHas()["world/region/r.0.0.mca"])
    // And changes are brought to the new one as before.
    assertTrue("instantSwap" in eventsOf { save(body = 2) })
  }

  @Test
  fun `a file that the recipe copies counts as the recipe`() {
    write("ops.json", "[]")
    write("propel.toml", RECIPE + "[[files]]\nsrc = \"ops.json\"\ndest = \"ops.json\"\n")
    beginAndWatch()
    assertTrue("built snp_2" in eventsOf { write("ops.json", "[{}]") })
  }

  @Test
  fun `a recipe that Propel would refuse is explained, and the server goes on`() {
    beginAndWatch()
    val server = host.live
    // What the server is told gets there on its own time.
    awaiting("the first word to the server") { "status ready" in host.events }
    eventsOf(WAITING) { write("propel.toml", RECIPE + "[wrong]\na = 1\n") }
    awaiting("word to the server") { host.events.isNotEmpty() }
    assertEquals(listOf("status error"), host.events.toList())
    assertSaid("propel.toml has")
    assertSaid("The server goes on as it is")
    assertEquals(server, host.live)
    round(WATCHING) { write("propel.toml", RECIPE) }
  }

  @Test
  fun `a server that has no plugins is refused, and the old one goes on`() {
    beginAndWatch()
    val server = host.live
    val velocity = "[server]\ntype = \"velocity@3.4.0\"\n"
    round(WAITING) { write("propel.toml", velocity) }
    assertSaid("The server goes on as it is")
    assertEquals(server, host.live)
  }

  @Test
  fun `a dependency that comes with a save gets a snapshot that has it waiting`() {
    writeJar(file("libs/Vault.jar"), "plugin.yml" to "name: Vault")
    write("propel.toml", "plugins = [\"libs/Vault.jar\"]\n$RECIPE")
    beginAndWatch(layered = false)
    gradle.nextMetadataFast = shop.copy(depend = listOf("Vault"))
    val events = eventsOf { save(body = 2) }
    assertTrue("kill" in events && "instantSwap" !in events && "reset" !in events, "$events")
  }

  @Test
  fun `in layers the same one will do, as it knows nothing of the plugin`() {
    beginAndWatch()
    gradle.nextMetadataFast = shop.copy(depend = listOf("Vault"))
    val events = eventsOf { save(body = 2) }
    assertTrue("reset" in events && "instantSwap" !in events, "$events")
    assertEquals(1, host.recipes.size)
  }

  @Test
  fun `a recipe that comes to the same server keeps its players, too`() {
    beginAndWatch()
    val events = eventsOf { write("propel.toml", "# a word\n$RECIPE") }
    assertTrue("reset" in events && "kill" !in events, "$events")
  }

  @Test
  fun `an EULA that is taken back stops the reload`() {
    beginAndWatch()
    round(WAITING) { write("propel.toml", RECIPE.replace("true", "false")) }
    assertSaid("the Minecraft EULA is not accepted")
    round(WAITING) { file("propel.toml").delete() }
    assertSaid("the file is gone")
  }

  @Test
  fun `a snapshot that does not build is explained, and the server goes on`() {
    beginAndWatch()
    val server = host.live
    host.buildProblem = {
      Problem("build_failed", "the server did not start", """{"log_tail":["a line of its log"]}""")
    }
    round(WAITING) { write("propel.toml", RECIPE + "[server.properties]\npvp = false\n") }
    assertSaid("the server did not start")
    assertSaid("a line of its log")
    assertEquals(server, host.live)
    host.buildProblem = { null }
    // Nothing but the plugin changed, and still the recipe is not on the server.
    assertTrue("built snp_2" in eventsOf { save(body = 2) })
  }

  @Test
  fun `without room for two, the old server stops first`() {
    beginAndWatch()
    serverWith("world/region/r.0.0.mca", "a house")
    host.buildProblem = { Problem("capacity_exhausted", "no memory").takeIf { host.live != null } }
    val events = eventsOf { write("propel.toml", RECIPE + "[server.properties]\npvp = false\n") }
    val order = listOf("build failed", "pullDelta", "kill", "built snp_2", "spawn snp_2")
    assertEquals(order, events.filter { it in order })
    assertSaid("There is no room for this beside the old server")
    assertEquals("a house", serverHas()["world/region/r.0.0.mca"])
  }

  @Test
  fun `without room for one, the developer hears so`() {
    host.buildProblem = { Problem("capacity_exhausted", "no memory") }
    round(WAITING) { begin() }
    assertSaid("Propel has no room for another server")
  }

  // ── Native ──────────────────────────────────────────────────────────

  @Test
  fun `natively, the plugin and its state are in every snapshot`() {
    write("build/libs/shop-1.0.jar", "a jar")
    beginAndWatch(RequestedMode.NATIVE)
    assertEquals(
        listOf("built snp_1", "spawn snp_1", "check", "deployComplete", "status ready"),
        host.events.toList(),
    )
    assertTrue("shop-1.0.jar" in host.recipes.single())
    assertSaid("native")

    // What the developer does there, by the names that the level has.
    serverWith("world/region/r.0.0.mca", "a house")
    serverWith("plugins/Shop/data.yml", "started: 1")
    assertTrue("instantSwap" in eventsOf { save(body = 2) })

    val events = eventsOf { save(2, "added") }
    val order = listOf("pullDelta", "built snp_2", "kill", "removed snp_1", "spawn snp_2", "check")
    assertEquals(order, events.filter { it in order })
    assertTrue("plugins/Shop/data.yml" in host.recipes.last(), host.recipes.last())
    assertTrue(".propel/native" in host.recipes.last(), host.recipes.last())
    assertTrue(host.calls.none { it.endsWith("/cool") }, "what is gone is in no memory")
  }

  @Test
  fun `natively, the last snapshot goes with the session`() {
    write("build/libs/shop-1.0.jar", "a jar")
    val running = beginAndWatch(RequestedMode.NATIVE)
    host.events.clear()
    running.stop()
    assertEquals(
        listOf("status saving", "pullDelta", "kill", "removed snp_1"),
        host.events.toList(),
    )
  }

  @Test
  fun `a snapshot that cannot be removed is only a warning`() {
    write("build/libs/shop-1.0.jar", "a jar")
    beginAndWatch(RequestedMode.NATIVE)
    host.removeProblem = Problem("in_use", "somebody else runs it")
    round(WATCHING) { save(1, "added") }
    assertSaid("Could not remove a snapshot")
  }

  @Test
  fun `natively, a plugin that did not start is found out`() {
    write("build/libs/shop-1.0.jar", "a jar")
    host.behavior = FakeCompanion.Behavior(loadProblem = "it is disabled")
    round(WAITING) { begin(RequestedMode.NATIVE) }
    assertSaid("Shop did not load: it is disabled")
  }

  @Test
  fun `natively, a jar that is not built is a build error`() {
    gradle.nextMetadataResult = MetadataResult.TaskFailed()
    round(WAITING) { begin(RequestedMode.NATIVE) }
    assertSaid("Build failed")
    assertTrue(host.events.isEmpty())
  }

  @Test
  fun `where the companion does not run, every change starts over, and it is said`() {
    write("build/libs/shop-1.0.jar", "a jar")
    write("propel.toml", RECIPE.replace("paper", "folia"))
    beginAndWatch()
    assertSaid("The world starts over with every change in this mode")
    assertNull(host.live!!.token, "nothing there could use it")
    val events = eventsOf { write("build/libs/shop-1.0.jar", "another jar").also { save(2) } }
    assertEquals(listOf("built snp_2", "kill", "removed snp_1", "spawn snp_2"), events)
  }
}
