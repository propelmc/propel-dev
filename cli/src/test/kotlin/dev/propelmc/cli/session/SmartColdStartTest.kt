package dev.propelmc.cli.session

import dev.propelmc.cli.config.RequestedMode
import dev.propelmc.cli.testing.FakeCompanion
import dev.propelmc.cli.testing.FakePropelHost.Problem
import dev.propelmc.cli.testing.SessionTestBase
import dev.propelmc.cli.testing.isLayerZero
import dev.propelmc.cli.testing.writeJar
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/**
 * Sessions that find neither layer: the first server is built as a whole, and layer 0 is made while
 * it runs. Those that follow start from the same, and layer 1 is made once that is outdated. `Lib`
 * would be in layer 1, and `Carts` waits.
 */
internal class SmartColdStartTest : SessionTestBase() {

  /** With time for room to come back, which the others have none of. */
  override val limits =
      SessionLimits(
          connectMs = 2_000,
          readyMs = 2_000,
          capacityMs = 5_000,
          deployMs = 2_000,
          saveMs = 2_000,
          finalSaveMs = 1_000,
          shutdownMs = 10_000,
          watchMs = 50,
      )

  @BeforeEach
  fun setUpPlugins() {
    write(
        "propel.toml",
        "plugins = [\"libs/Lib.jar\", \"libs/Carts.jar\"]\n$RECIPE$LIB_FILE$CARTS_FILE",
    )
    writeJar(file("libs/Lib.jar"), "plugin.yml" to "name: Lib\nload: STARTUP")
    writeJar(file("libs/Carts.jar"), "plugin.yml" to "name: Carts")
    write("dev/lib.yml", "lib: 1")
    write("dev/lines.yml", "lines: 1")
    gradle.nextMetadataFast = shop.copy(depend = listOf("Carts"))
    host.isHeld = ::isLayerZero
  }

  private fun beginCold() = begin(smartCold = true)

  /** Begins one whose layer 0 is not done before [openGate]. */
  private fun beginHeld(): Running {
    host.buildGate = CountDownLatch(1)
    return round(WATCHING, ::beginCold).also { awaitWarmUp() }
  }

  private fun openGate() = host.buildGate.countDown()

  private fun awaitWarmUp(count: Int = 1) =
      awaiting("warm-up $count") { host.recipes.count(::isLayerZero) >= count }

  private fun awaitBuilt(snapshot: String) =
      awaiting(snapshot) { "built $snapshot" in host.events && warmers().isEmpty() }

  private fun madeOf(events: List<String>) = events.filter {
    it.substringBefore(' ') in setOf("built", "found", "spawn", "checkpoint")
  }

  /** Has the next session start [snapshot] early, and Gradle wait for that and do [andThen]. */
  private fun expectEarly(snapshot: String, andThen: () -> Unit = {}) {
    leaveBuildOf(shop.copy(depend = listOf("Carts")))
    gradle.duringBuild = {
      gradle.duringBuild = {}
      awaiting("early server") { "spawn $snapshot" in host.events }
      andThen()
    }
  }

  /** The idle session looks every 50 ms whether there is something to warm. */
  private fun someTime() = Thread.sleep(200)

  // ── Which way it goes ───────────────────────────────────────────────

  @Test
  fun `the first server is built as a whole, and layer 0 made once it runs`() {
    round(WATCHING, ::beginCold)
    awaitBuilt("snp_2")

    val events = host.events.toList()
    assertEquals(listOf("built snp_1", "spawn snp_1", "built snp_2"), madeOf(events))
    assertTrue("deployComplete" in events.takeWhile { it != "built snp_2" }, "$events")
    assertFalse(isLayerZero(host.recipes[0]))
    assertTrue(isLayerZero(host.recipes[1]))
    assertSaid("Built as a whole: the server that all projects share is not there yet")
    someTime()
    assertEquals(2, host.recipes.size, "once is enough")
    assertEquals(listOf("snp_2"), host.cooled.toList(), "no server is from it yet")
    assertEquals(1, host.servers.count { it.isUp })
  }

  @Test
  fun `nothing of it is seen`() {
    beginHeld()
    val before = screen.writes.size
    openGate()
    awaitBuilt("snp_2")
    someTime()
    assertEquals(emptyList<String>(), screen.writes.drop(before))
  }

  @Test
  fun `the next sessions start early from the same, and from layer 1 once there is one`() {
    round(WATCHING, ::beginCold).also { awaitBuilt("snp_2") }.stop()
    val before = timesSaid("Built as a whole")

    repeat(2) {
      expectEarly("snp_1")
      assertEquals(listOf("spawn snp_1"), madeOf(eventsOf { beginCold() }), "nothing changed")
      someTime()
      assertEquals(2, host.recipes.size, "layer 0 is there")
      running().stop()
    }
    assertEquals(before, timesSaid("Built as a whole"), "which is no news")

    writeJar(file("libs/Carts.jar"), "plugin.yml" to "name: Carts\nversion: 2")
    assertEquals(listOf("spawn snp_2", "checkpoint snp_3"), madeOf(eventsOf { beginCold() }))
    running().stop()

    expectEarly("snp_3")
    assertEquals(listOf("spawn snp_3"), madeOf(eventsOf { beginCold() }))
    assertEquals(2, host.recipes.size)
  }

  @Test
  fun `a build that changes what the early server has in it makes layer 1 instead`() {
    round(WATCHING, ::beginCold).also { awaitBuilt("snp_2") }.stop()
    expectEarly("snp_1") { write("dev/lines.yml", "lines: 2 of them") }
    assertEquals(
        listOf("spawn snp_1", "spawn snp_2", "checkpoint snp_3"),
        madeOf(eventsOf { beginCold() }),
    )
    assertEquals(1, host.servers.count { it.isUp })
    assertEquals(setOf("snp_1", "snp_2"), host.cooled.toSet(), "only the last is needed")
  }

  @Test
  fun `one that only seems to be there gives way to layer 1`() {
    round(WATCHING, ::beginCold).also { awaitBuilt("snp_2") }.stop()
    host.expire("snp_1")
    host.seemUsable += "snp_1"
    leaveBuildOf(shop.copy(depend = listOf("Carts"))) // So the early server is refused as well.
    val events = madeOf(eventsOf { beginCold() })
    assertEquals(listOf("spawn snp_2", "checkpoint snp_3"), events)
    assertEquals(1, host.servers.count { it.isUp })
  }

  @Test
  fun `one that turns out to be gone at a reload does, too`() {
    round(WATCHING, ::beginCold)
    awaitBuilt("snp_2")
    serverWith("world/region/r.0.0.mca", "a house")
    host.expire("snp_1")
    host.seemUsable += "snp_1"
    val events = eventsOf { save(1, "added") }
    assertEquals(listOf("spawn snp_2", "checkpoint snp_3"), madeOf(events))
    assertEquals("a house", serverHas()["world/region/r.0.0.mca"])
    assertEquals(1, host.servers.count { it.isUp })
  }

  @Test
  fun `a project without a layer of its own has nothing to gain, and gets layer 0 itself`() {
    write("propel.toml", RECIPE)
    gradle.nextMetadataFast = shop
    host.isHeld = { false }
    round(WATCHING, ::beginCold)
    someTime()
    assertEquals(listOf("built snp_1", "spawn snp_1"), madeOf(host.events))
    assertTrue(isLayerZero(host.recipes.single()))
    assertNotSaid("Built as a whole")
  }

  @Test
  fun `who wants both layers at once gets them, and so does who asks for new ones`() {
    round(WATCHING) { begin(smartCold = false) }.stop()
    assertEquals(listOf("built snp_1", "spawn snp_1", "checkpoint snp_2"), madeOf(host.events))
    listOf("snp_1", "snp_2").forEach(host::expire)
    assertEquals(
        listOf("built snp_3", "spawn snp_3", "checkpoint snp_4"),
        madeOf(eventsOf { begin(smartCold = true, refreshBase = true) }),
    )
    assertNotSaid("Built as a whole")
  }

  @Test
  fun `without layers there is none to make, nor natively`() {
    round(WATCHING) { begin(smartCold = true, layered = false) }.also { someTime() }.stop()
    write("build/libs/shop-1.0.jar", "a jar")
    round(WATCHING) { begin(smartCold = true, mode = RequestedMode.NATIVE) }
    someTime()
    assertFalse(host.recipes.any(::isLayerZero))
  }

  @Test
  fun `nor for a project that needs its server built as a whole anyway`() {
    write("propel.toml", file("propel.toml").readText() + "[snapshot]\nsettle = \"1s\"\n")
    round(WATCHING, ::beginCold)
    someTime()
    assertSaid("Built as a whole: [snapshot] in propel.toml says how the server starts")
    assertFalse(host.recipes.any(::isLayerZero))
  }

  @Test
  fun `a layer 0 that only seems to be there is made again in the background`() {
    round(WATCHING, ::beginCold).also { awaitBuilt("snp_2") }.stop()
    host.expire("snp_2")
    host.seemUsable += "snp_2"
    write("dev/lib.yml", "lib: 2 of them")
    val events = eventsOf { beginCold() }
    assertTrue("built snp_3" in events, events.toString())
    awaitBuilt("snp_4")
    assertTrue(isLayerZero(host.recipes.last()))
  }

  // ── What comes after it ─────────────────────────────────────────────

  @Test
  fun `a server that has to start again is from the same`() {
    round(WATCHING, ::beginCold)
    awaitBuilt("snp_2")
    val events = eventsOf { write("propel.toml", file("propel.toml").readText() + "\n# Note\n") }
    assertTrue("reset" in events, events.toString())
    assertEquals(emptyList<String>(), madeOf(events))
  }

  @Test
  fun `a change of a plugin that waits takes the session into layers, or of its files`() {
    round(WATCHING, ::beginCold)
    awaitBuilt("snp_2")
    val events = eventsOf { write("dev/lines.yml", "lines: 2 of them") }
    assertEquals(listOf("spawn snp_2", "checkpoint snp_3"), madeOf(events))
    assertEquals("lines: 2 of them", serverHas()["plugins/Carts/lines.yml"])
    val next = eventsOf {
      writeJar(file("libs/Carts.jar"), "plugin.yml" to "name: Carts\nversion: 2")
    }
    assertTrue("reset" in next, next.toString())
    assertEquals(emptyList<String>(), madeOf(next), "from then on it is in no snapshot")
  }

  private val longOnce = "This takes longer, but only this once: the new snapshot is made without"

  @Test
  fun `before that is made, the session says why it takes longer, and only then`() {
    beginHeld()
    val events = eventsOf {
      writeCarts(2)
      assertSaid("$longOnce libs/Carts.jar, and later changes to it need none")
      openGate()
    }
    assertEquals(listOf("built snp_2", "spawn snp_2", "checkpoint snp_3"), madeOf(events))
    val before = timesSaid(longOnce)
    round(WATCHING) { writeCarts(3) }
    round(WATCHING) { write("dev/lib.yml", "lib: 2 of them") }
    assertEquals(before, timesSaid(longOnce))
  }

  @Test
  fun `it names every file that takes no other snapshot from then on, and no other one`() {
    val download = "a/Libraries.class" to "https://repo1.maven.org/maven2/"
    fun writePerms(version: Int) =
        writeJar(
            file("libs/Perms.jar"),
            "plugin.yml" to "name: Perms\nversion: $version",
            download,
        )
    writePerms(1)
    write("dev/perms.yml", "perms: 1")
    write(
        "propel.toml",
        "plugins = [\"libs/Lib.jar\", \"libs/Carts.jar\", \"libs/Perms.jar\"]\n" +
            "$RECIPE$LIB_FILE$CARTS_FILE" +
            "[[files]]\nsrc = \"dev/perms.yml\"\ndest = \"plugins/Perms/perms.yml\"\n",
    )
    gradle.nextMetadataFast = shop.copy(depend = listOf("Carts", "Perms"))
    round(WATCHING) { begin(smartCold = true, debounceMs = 200) }
    round(WATCHING) {
      writeCarts(2)
      writePerms(2)
      write("dev/lines.yml", "lines: 2 of them")
      write("dev/perms.yml", "perms: 2 of them")
      write("dev/lib.yml", "lib: 2 of them")
    }
    assertSaid("$longOnce libs/Carts.jar (+1 more), and later changes to them need none")
    val before = timesSaid(longOnce)
    round(WATCHING) {
      writeCarts(3)
      write("dev/lib.yml", "lib: 3 of them, each")
    }
    assertEquals(before, timesSaid(longOnce), "this time it is for Lib")
  }

  @Test
  fun `nothing of the kind is said of a change that takes a snapshot each time`() {
    round(WATCHING, ::beginCold)
    awaitBuilt("snp_2")
    val events = eventsOf { write("dev/lib.yml", "lib: 2 of them") }
    assertEquals(listOf("spawn snp_2", "checkpoint snp_3"), madeOf(events))
    assertNotSaid(longOnce)
  }

  @Test
  fun `nor where Propel cannot make it in layers`() {
    host.likeGvisor()
    round(WATCHING) { begin(smartCold = true, debounceMs = 200) }
    val before = timesSaid("Snapshot built")
    round(WATCHING) {
      writeCarts(2)
      write("dev/lib.yml", "lib: 2 of them") // Or it knows by now that this comes to nothing.
    }
    assertTrue(timesSaid("Snapshot built") > before)
    assertSaid("Built as a whole: this Propel runtime takes no checkpoints")
    assertNotSaid(longOnce)
  }

  private fun writeCarts(version: Int) =
      writeJar(file("libs/Carts.jar"), "plugin.yml" to "name: Carts\nversion: $version")

  @Test
  fun `the next change of the server takes the session into layers`() {
    host.behavior = FakeCompanion.Behavior(dependencies = listOf("Carts"))
    round(WATCHING, ::beginCold)
    host.behavior = FakeCompanion.Behavior() // In layers, it hears of Carts from the session.
    awaitBuilt("snp_2")
    serverWith("world/region/r.0.0.mca", "a house")
    serverWith("plugins/Carts/trains.yml", "fast")
    val before = host.live!!

    val events = eventsOf { write("dev/lib.yml", "lib: 2 of them") }

    assertEquals(listOf("spawn snp_2", "checkpoint snp_3"), madeOf(events))
    assertFalse(before.isUp)
    assertEquals("a house", serverHas()["world/region/r.0.0.mca"])
    assertEquals("fast", serverHas()["plugins/Carts/trains.yml"])
    assertEquals(1, host.servers.count { it.isUp })
    assertEquals(2, host.recipes.size)
  }

  @Test
  fun `a session that follows too soon starts early from the same server, and makes it then`() {
    beginHeld().stop()
    awaiting("end of the build") { "build cancelled" in host.events }
    expectEarly("snp_1")
    assertEquals(listOf("spawn snp_1"), madeOf(eventsOf { beginCold() }), "that one, and once")
    openGate()
    awaitBuilt("snp_2")
  }

  @Test
  fun `so does one after a layer 0 that had expired`() {
    round(WATCHING, ::beginCold).also { awaitBuilt("snp_2") }.stop()
    host.expire("snp_2")
    host.buildGate = CountDownLatch(1)
    round(WATCHING, ::beginCold).also { awaitWarmUp(2) }.stop()
    expectEarly("snp_1")
    assertEquals(listOf("spawn snp_1"), madeOf(eventsOf { beginCold() }))
  }

  @Test
  fun `but not where both layers are to be made at once`() {
    beginHeld().stop()
    awaiting("end of the build") { "build cancelled" in host.events }
    leaveBuildOf(shop.copy(depend = listOf("Carts")))
    openGate()
    val events = madeOf(eventsOf { begin(smartCold = false) })
    assertEquals(listOf("built snp_2", "spawn snp_2", "checkpoint snp_3"), events)
  }

  @Test
  fun `a layer 0 that expires while the session goes on is made again`() {
    round(WATCHING, ::beginCold)
    awaitBuilt("snp_2")
    host.expire("snp_2")
    val events = eventsOf { write("dev/lib.yml", "lib: 2 of them") }
    assertEquals(listOf("built snp_3", "spawn snp_3", "checkpoint snp_4"), madeOf(events))
    assertTrue(isLayerZero(host.recipes.last()))
  }

  @Test
  fun `one that could not be made in the background is made by the first change`() {
    host.buildProblem = { Problem("boot_failed", "not now").takeIf { _ -> isLayerZero(it) } }
    round(WATCHING, ::beginCold)
    awaiting("failure") { "build failed" in host.events && warmers().isEmpty() }
    host.buildProblem = { null }
    val events = eventsOf { write("dev/lib.yml", "lib: 2 of them") }
    assertEquals(listOf("built snp_2", "spawn snp_2", "checkpoint snp_3"), madeOf(events))
  }

  // ── That it is in nobody's way ──────────────────────────────────────

  @Test
  fun `patches and swaps go on beside it`() {
    beginHeld()
    assertTrue("instantSwap" in eventsOf { save(2) })
    assertTrue("reset" in eventsOf { save(2, "added") })
    openGate()
    awaitBuilt("snp_2")
    assertFalse("build cancelled" in host.events)
  }

  @Test
  fun `a change that needs it waits for it, and is in layers from then on`() {
    beginHeld()
    val before = timesSaid("Built as a whole")
    val events = eventsOf {
      write("dev/lib.yml", "lib: 2 of them")
      awaiting("a snapshot") { SessionRecord.read(project)?.doing == "Preparing the snapshot" }
      someTime()
      openGate()
    }
    assertEquals(listOf("built snp_2", "spawn snp_2", "checkpoint snp_3"), madeOf(events))
    assertFalse("build cancelled" in host.events)
    assertEquals(2, host.recipes.size, "it is not begun again")
    val next = madeOf(eventsOf { write("dev/lib.yml", "lib: 3 of them, each") })
    assertEquals(listOf("spawn snp_2", "checkpoint snp_4"), next)
    assertEquals(before, timesSaid("Built as a whole"))
  }

  @Test
  fun `one of the server itself ends it, and has both layers made of the new one`() {
    beginHeld()
    val events = eventsOf {
      write("propel.toml", file("propel.toml").readText() + "[vm]\nmemory_mib = 2048\n")
      awaitWarmUp(2)
      awaiting("cancelled build") { "build cancelled" in host.events } // Or it would be done.
      openGate()
    }
    assertEquals(listOf("built snp_2", "spawn snp_2", "checkpoint snp_3"), madeOf(events))
    assertTrue("memory_mib = 2048" in host.recipes.last())
  }

  private val wholeRecipe
    get() = file("propel.toml").readText() + "[snapshot]\nsettle = \"1s\"\n"

  @Test
  fun `a server that is to be built as a whole ends it first`() {
    beginHeld()
    val meanwhile = mutableListOf<Int>()
    host.buildProblem = { recipe ->
      if (!isLayerZero(recipe)) meanwhile += warmers().size
      null
    }
    assertTrue("built snp_2" in eventsOf { write("propel.toml", wholeRecipe) })
    assertEquals(listOf(0), meanwhile)
    awaiting("end of it") { "build cancelled" in host.events }
  }

  /** As Propel, which takes a moment to have the room of a build back that was cancelled. */
  private fun refuse(times: Int, isRefused: (String) -> Boolean) {
    val left = AtomicInteger(times)
    host.buildProblem = { recipe ->
      Problem("capacity_exhausted", "no memory").takeIf {
        isRefused(recipe) && left.getAndDecrement() > 0
      }
    }
  }

  @Test
  fun `the room that it had is waited for, and no server stops for it`() {
    beginHeld()
    val before = host.live!!
    refuse(times = 2) { before.isUp && !isLayerZero(it) }
    val events = eventsOf { write("propel.toml", wholeRecipe) }
    assertEquals(2, events.count { it == "build failed" }, events.toString())
    assertTrue(events.indexOf("built snp_2") in 0 until events.indexOf("reset snp_2"), "$events")
    assertNotSaid("There is no room")
  }

  @Test
  fun `a server that has to start again ends it first`() {
    beginHeld()
    round(WAITING) { host.live!!.end() }
    val events = eventsOf { save(1, "added") }
    assertEquals(listOf("spawn snp_1"), madeOf(events))
    awaiting("end of the first") { "build cancelled" in host.events }
    awaitWarmUp(2)
  }

  @Test
  fun `a swap that finds no room beside it goes on with a new server`() {
    beginHeld()
    serverWith("world/region/r.0.0.mca", "a house")
    host.resetProblem = Problem("capacity_exhausted", "no memory")
    val events = eventsOf { save(1, "added") }
    assertEquals(listOf("spawn snp_1"), madeOf(events))
    assertEquals("a house", serverHas()["world/region/r.0.0.mca"])
    awaiting("end of the first") { "build cancelled" in host.events }
    assertEquals(1, host.servers.count { it.isUp })
  }

  @Test
  fun `the end of the session ends it, and leaves nothing`() {
    val session = beginHeld()
    session.stop()
    awaiting("end of the build") { "build cancelled" in host.events }
    assertEquals(emptyList<Thread>(), warmers())
    assertNull(host.live)
    assertFalse("snp_2" in cacheDir.resolve("snapshots.json").toFile().readText())
    assertNull(session.failure)
  }

  @Test
  fun `what goes wrong with it is nobody's concern, and not tried again`() {
    for (code in listOf("capacity_exhausted", "in_use", "boot_failed")) {
      host.recipes.clear()
      host.events.clear()
      host.buildProblem = { recipe -> Problem(code, "not now").takeIf { isLayerZero(recipe) } }
      val session = round(WATCHING, ::beginCold)
      awaiting("failure") { host.events.contains("build failed") && warmers().isEmpty() }
      val before = screen.writes.size
      someTime()
      assertEquals(1, host.recipes.count(::isLayerZero), code)
      assertEquals(emptyList<String>(), screen.writes.drop(before))
      assertTrue(host.live!!.isUp)
      assertTrue("reset" in eventsOf { save(1, "for$code") }, "the session goes on")
      assertNotSaid("not now")
      session.stop()
    }
  }

  @Test
  fun `a server whose plugin does not run is seen to first`() {
    host.behavior = FakeCompanion.Behavior(loadProblem = "it does not enable")
    round(WAITING, ::beginCold)
    someTime()
    assertFalse(host.recipes.any(::isLayerZero))
    host.behavior = FakeCompanion.Behavior()
    round(WATCHING) { save(1, "added") }
    awaitBuilt("snp_2")
  }

  private companion object {
    const val LIB_FILE = "[[files]]\nsrc = \"dev/lib.yml\"\ndest = \"plugins/Lib/config.yml\"\n"
    const val CARTS_FILE =
        "[[files]]\nsrc = \"dev/lines.yml\"\ndest = \"plugins/Carts/lines.yml\"\n"
  }
}
