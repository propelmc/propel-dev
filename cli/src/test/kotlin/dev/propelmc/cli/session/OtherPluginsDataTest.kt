package dev.propelmc.cli.session

import dev.propelmc.cli.config.RequestedMode
import dev.propelmc.cli.ipc.NotRunning
import dev.propelmc.cli.testing.FakeCompanion
import dev.propelmc.cli.testing.SessionTestBase
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** What becomes of the data of the plugins that start with the project's, and of `[[files]]`. */
internal class OtherPluginsDataTest : SessionTestBase() {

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
    val events = eventsOf { write("propel.toml", RECIPE + "[vm]\nvcpus = 3\n") }
    assertTrue(events.any { it.startsWith("reset snp_") }, "$events")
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
  fun `d says that a file for the plugin itself is not copied again`() {
    write("config.yml", "from the project")
    write("trains.yml", "from the project")
    write("ops.json", "[]")
    val others = copies("trains.yml", "plugins/Trains/trains.yml") + copies("ops.json", "ops.json")
    write("propel.toml", RECIPE + copies("config.yml", "plugins/Shop/config.yml") + others)
    beginWithTrains()
    serverWith("plugins/Shop/config.yml", "edited in the game")
    serverWith("ops.json", "[]")
    round(WATCHING) { press('d') }
    assertSaid("Shop keeps its own data, so these are not copied again: config.yml (if_missing)")
    assertSaid("r + Enter or 'propel dev reload --fresh-world' starts that over as well")
    assertEquals("edited in the game", serverHas()["plugins/Shop/config.yml"])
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
    assertSaid(
        "If its data is the reason, d + Enter or 'propel dev reload --fresh-data' starts it over"
    )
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
}
