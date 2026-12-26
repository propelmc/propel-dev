package dev.propelmc.companion

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mockbukkit.mockbukkit.MockBukkit
import org.mockbukkit.mockbukkit.world.WorldMock

/** [WorldSyncHandler] with the plugin and those it builds on: their data, and how they stop. */
internal class WorldSyncPluginsTest : WorldSyncTestBase() {

  // ── The plugins it builds on ────────────────────────────────────────

  @Test
  fun `their data goes in while they wait, each by itself`() {
    dependenciesWait("Trains", "Economy")
    write("plugins/Trains/old.yml", "from the first start")
    write("plugins/Economy/old.yml", "from the first start")

    val report = push("plugins/MyPlugin/a.yml" to "a", "plugins/Trains/trains.yml" to "t")

    assertEquals(HostTransferStatus.OK, report.status, report.message)
    assertEquals("t", file("plugins/Trains/trains.yml").readText())
    assertFalse(file("plugins/Trains/old.yml").exists())
    assertTrue(file("plugins/Economy/old.yml").exists(), "there was nothing for this one")
  }

  @Test
  fun `what one downloaded for the snapshot stays beside what is sent`() {
    dependenciesWait("Trains")
    val downloads =
        listOf("libs/new.jar", "libs/new.pom", "natives/a/lib.so", "cities.mmdb", "tool")
    for (path in downloads + "libs/both.jar") write("plugins/Trains/$path", "of this version")

    push("plugins/Trains/libs/both.jar" to "kept", "plugins/Trains/libs/old.jar" to "kept")

    val place = file("plugins/Trains")
    assertEquals(
        downloads.associateWith { "of this version" } +
            mapOf("libs/both.jar" to "kept", "libs/old.jar" to "kept"),
        place.walk().filter { it.isFile }.associate { "${it.relativeTo(place)}" to it.readText() },
    )
  }

  /** It would take a new database for the last server's, and never look for the old one. */
  @Test
  fun `the settings and databases that it made there do not`() {
    dependenciesWait("Trains")
    val made =
        listOf("config.yml", "a/lang.JSON", "trains-v2.mv.db", "t.sqlite", "t.db-wal", "x.dat")
    for (path in made) write("plugins/Trains/$path", "new and empty")

    push("plugins/Trains/trains.mv.db" to "kept")

    val place = file("plugins/Trains")
    assertEquals(listOf("trains.mv.db"), place.walk().filter { it.isFile }.map { it.name }.toList())
  }

  @Test
  fun `one that is not among them gets no files, and neither does one that runs`() {
    dependenciesWait("Trains")
    assertTrue(push("plugins/Chat/a.yml" to "a").message!!.contains("no place for"))
    assertTrue(push("plugins/Trains" to "a").message!!.contains("no place for"))

    dependencies.startBeforePlugin()
    write("plugins/Trains/a.yml", "its own")
    val late = push("plugins/Trains/a.yml" to "a", "plugins/MyPlugin/a.yml" to "a")

    assertTrue(late.message!!.startsWith("'Trains' runs already"), late.message)
    assertEquals("its own", file("plugins/Trains/a.yml").readText())
    assertFalse(file("plugins/MyPlugin").exists(), "a refusal has changed nothing")
  }

  @Test
  fun `their data comes back once they have stopped, in the opposite order`() {
    val order = mutableListOf<String>()
    fun saving(name: String) =
        busy(name) {
          order += name
          write("plugins/$name/data.yml", "saved by $name")
        }
    val economy = saving("Economy")
    val trains = saving("Trains")
    saving("MyPlugin")
    dependenciesRun(economy, trains)

    pull("plugins/Economy/kept.yml" to "x")

    assertEquals(listOf("MyPlugin", "Trains", "Economy"), order)
    assertEquals(
        listOf("MyPlugin", "Trains").associate { "plugins/$it/data.yml" to "saved by $it" },
        ipc.files.filterKeys { it.startsWith("plugins/") },
        "this server was never given what is kept for Economy, so its own does not replace that",
    )
    assertEquals(emptyList<String>(), ipc.deleted)
  }

  @Test
  fun `natively, one that builds on the plugin stops before it`() {
    val order = mutableListOf<String>()
    val plugins = listOf("Trains", "MyPlugin", "Addon").map { busy(it) { order += it } }
    dependenciesRun(*plugins.toTypedArray())

    pull()

    assertEquals(listOf("Addon", "MyPlugin", "Trains"), order)
  }

  @Test
  fun `what one left that did not start does not replace what is kept`() {
    dependenciesWait("Trains")
    push("plugins/Trains/a.yml" to "a", "plugins/MyPlugin/a.yml" to "a")
    dependencies.startBeforePlugin()
    write("plugins/Trains/a.yml", "broken")
    file("plugins/MyPlugin/a.yml").delete()

    pull("plugins/Trains/a.yml" to "a", "plugins/MyPlugin/a.yml" to "a")

    assertFalse(ipc.files.keys.any { it.startsWith("plugins/Trains") }, "${ipc.files.keys}")
    assertEquals(listOf("plugins/MyPlugin/a.yml"), ipc.deleted)
  }

  // ── Data that is not kept ───────────────────────────────────────────

  @Test
  fun `whoever else changes data here is named, as it goes with this server`() {
    dependenciesWait("Trains")
    for (name in listOf("Shops", "Signs", "Quiet", "Companion", "MyPlugin")) {
      MockBukkit.createMockPlugin(name)
      write("plugins/$name/data/a.yml", "from the snapshot")
    }
    write("plugins/Signs/data/b.yml", "from the snapshot")
    root.walk().forEach { it.setLastModified(1_000_000) }
    assertEquals(emptyList<String>(), pull().lost, "nothing was deployed yet")

    unkept.deployed()
    Thread.sleep(20)
    for (name in listOf("Shops", "Trains", "Companion", "MyPlugin")) {
      write("plugins/$name/data/a.yml", "changed")
    }
    file("plugins/Signs/data/b.yml").delete()

    assertEquals(setOf("Shops", "Signs"), pull().lost.toSet())
  }

  // ── The plugin ──────────────────────────────────────────────────────

  @Test
  fun `the plugin is disabled first, so that it saves what it has in memory`() {
    val plugin = MockBukkit.createMockPlugin("MyPlugin")

    pull()
    assertFalse(plugin.isEnabled)
    assertEquals(HostTransferStatus.OK, pull().status, "a second time it is off already")
  }

  @Test
  fun `a world that the plugin unloads as it goes is sent all the same`() {
    loadDevWorld()
    write("dev/region/a.mca", "a")
    busy("MyPlugin") { server.removeWorld(server.getWorld("dev") as WorldMock) }

    pull()

    assertEquals("a", ipc.files["world/region/a.mca"])
    assertTrue(server.saved.isEmpty(), "there is nothing left to save")
  }

  @Test
  fun `what the plugin saves on another thread is waited for`() {
    val plugin = MockBukkit.createMockPlugin("MyPlugin")
    val running = CountDownLatch(1)
    server.scheduler.runTaskAsynchronously(
        plugin,
        Runnable {
          running.countDown()
          Thread.sleep(300)
          write("plugins/MyPlugin/late.yml", "saved")
        },
    )
    assertTrue(running.await(5, TimeUnit.SECONDS))

    pull()

    assertEquals("saved", ipc.files["plugins/MyPlugin/late.yml"])
  }
}
