package dev.propelmc.cli.session

import dev.propelmc.cli.config.PluginSource
import dev.propelmc.cli.config.PropelTomlReader
import dev.propelmc.cli.propel.Features
import dev.propelmc.cli.testing.FakeCompanion
import dev.propelmc.cli.testing.FakePropelHost
import dev.propelmc.cli.testing.FakePropelHost.Problem
import dev.propelmc.cli.testing.SessionTestBase
import dev.propelmc.cli.testing.jarBytes
import dev.propelmc.cli.testing.writeJar
import java.util.concurrent.CountDownLatch
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/**
 * Sessions whose base snapshot is made in layers, in a project whose plugin builds on `Carts`,
 * which waits, and has nothing to do with `Lib`, which starts with the server.
 */
internal class LayeredSessionTest : SessionTestBase() {

  private val twoPlugins =
      """
      plugins = ["modrinth:lib@2.0", "libs/Carts.jar"]

      $RECIPE
      [[files]]
      src = "dev/lib.yml"
      dest = "plugins/Lib/config.yml"

      [[files]]
      src = "dev/lines.yml"
      dest = "plugins/Shop/lines.yml"
      """
          .trimIndent()

  @BeforeEach
  fun setUpPlugins() {
    write("propel.toml", twoPlugins)
    carts("1")
    write("dev/lib.yml", "lib: 1")
    write("dev/lines.yml", "lines: 1")
    publishLib("1")
    gradle.nextMetadataFast = shop.copy(depend = listOf("Carts"))
  }

  private fun publishLib(version: String) {
    val lib =
        jarBytes(
            "plugin.yml" to "$LIB\nversion: $version",
            "paper-plugin.yml" to LIB,
        )
    host.published["modrinth:lib@2.0"] = "Lib.jar" to lib
  }

  private fun carts(version: String) =
      writeJar(file("libs/Carts.jar"), "plugin.yml" to "name: Carts\n#$version")

  /** Without what comes after the server is there, which is the same for every way to one. */
  private fun List<String>.ofServers() = filterNot {
    it.startsWith("status") || it in setOf("load", "deployComplete", "pullDelta")
  }

  private fun recipe(index: Int) = PropelTomlReader.read(host.recipes[index])

  @Test
  fun `the server that became the snapshot is the session's first one`() {
    beginAndWatch()

    assertEquals(
        listOf(
            "built snp_1",
            "spawn snp_1",
            "install [Lib.jar], waiting []",
            "checkpoint snp_2",
            "metadata",
            "install [], waiting [Carts]",
            "pushFiles",
            "generate",
        ),
        host.events.toList().ofServers(),
    )
    assertEquals(1, recipe(0).plugins.size, "the companion alone")
    val server = host.live!!
    assertEquals("world", server.metadata!!.get("dev_world").asString)
    assertEquals(listOf("waiting/Carts.jar"), server.companion!!.installed.toList())
    assertEquals("lines: 1", serverHas()["plugins/Shop/lines.yml"], "it was in neither layer")
    assertEquals(
        setOf("now/Lib.jar", "files/plugins/Lib/config.yml"),
        host.servers.first().companion!!.installed.toSet(),
    )
    assertSaid("Snapshot built")
    assertSaid("plugins: Lib")
    assertSaid("checkpoint: taking the snapshot")
    assertNotSaid("Built as a whole")
  }

  @Test
  fun `every server is Propel Dev's, also the one that a snapshot is made in`() {
    beginAndWatch()
    round(WATCHING) { write("dev/lib.yml", "lib: 2 of them") }
    val asked = host.spawnRequests
    assertTrue(asked.any { it.get("name").asString.endsWith("-next") }, "$asked")
    assertEquals(setOf("dev"), asked.map { it.get("owner")?.asString }.toSet())
  }

  @Test
  fun `the token that is in the snapshot opens no server of the session's`() {
    beginAndWatch()
    val (builder, server) = host.servers.first() to host.live!!
    assertTrue(builder.metadata!!.get("deploy_pending").asBoolean)
    val token = server.token!!
    assertFalse(host.recipes.any { token in it })
    round(WATCHING) { save(1, "added") }
    assertEquals(token, host.live!!.token)
    // The builder's companion knew its own alone, and the successor started with that one.
    assertNotEquals(token, builder.token)
  }

  @Test
  fun `the next session finds both layers`() {
    beginAndWatch().stop()
    assertNull(host.live)
    val events = eventsOf { begin() }
    assertEquals(
        listOf("spawn snp_2", "install [], waiting [Carts]"),
        events.ofServers().take(2),
    )
    assertEquals(1, host.recipes.size, "Propel does not look for a newer Paper")
    val looks = host.calls.filter { it.startsWith("GET /v1/snapshots/dev-l1-") }
    assertEquals(1, looks.toSet().size, "both find it by the same name")
    assertEquals(0, host.calls.count { it == "GET /v1/snapshots/snp_1" }, host.calls.toString())
    assertSaid("Snapshot found")
  }

  @Test
  fun `a structural change restores the upper layer, and what waits comes again`() {
    beginAndWatch()
    serverWith("plugins/Carts/trains.yml", "fast")
    val events = eventsOf { save(1, "added") }
    assertEquals(
        listOf("reset", "install [], waiting [Carts]", "pushFiles", "refresh"),
        events.ofServers(),
    )
    assertEquals("fast", serverHas()["plugins/Carts/trains.yml"], "its data is kept")
  }

  @Test
  fun `another build of what waits, or a file of the project's, takes the same snapshot`() {
    beginAndWatch()
    serverWith("world/region/r.0.0.mca", "a house")
    for (change in listOf({ carts("2") }, { write("dev/lines.yml", "lines: 2 of them") })) {
      val events = eventsOf { change() }
      assertEquals(
          listOf("reset", "install [], waiting [Carts]", "pushFiles", "refresh"),
          events.ofServers(),
          "which keeps the players",
      )
    }
    assertEquals(1, host.recipes.size)
    assertEquals("lines: 2 of them", serverHas()["plugins/Shop/lines.yml"])
    assertEquals("a house", serverHas()["world/region/r.0.0.mca"])
  }

  @Test
  fun `so does a plugin that begins to build on another one, or on one less`() {
    beginAndWatch()
    val events = eventsOf {
      gradle.nextMetadataFast = shop.copy(depend = listOf("Carts", "Missing"))
      save(1, "added")
    }
    assertEquals(listOf("reset", "install [], waiting [Carts]"), events.ofServers().take(2))
  }

  @Test
  fun `what the agent records comes with the plugin, and a method body is patched`() {
    beginAndWatch()
    assertTrue("-javaagent:/srv/server/.propel-dev/propel-dev-agent.jar=-" in recipe(0).java.args)
    assertEquals(shop.recordedPackages, host.live!!.companion!!.recorded)
    assertNull(host.servers.first().companion!!.recorded)
    val events = eventsOf { save(2) }
    assertTrue("instantSwap" in events, events.toString())
    assertTrue(events.ofServers().none { it == "reset" || it.startsWith("install") }, "$events")
  }

  @Test
  fun `the world that another recipe describes takes another server, if not another snapshot`() {
    beginAndWatch()
    val events = eventsOf {
      write("propel.toml", "$twoPlugins\n[server.properties]\nlevel-name = \"arena\"\n")
    }
    assertEquals(listOf("metadata", "reset snp_2"), events.ofServers().take(2))
    assertEquals("arena", host.live!!.metadata!!.get("dev_world").asString)
    assertEquals(1, host.recipes.size)
  }

  @Test
  fun `a jar from elsewhere that is gone from the cache is fetched again for the next server`() {
    val bytes = jarBytes("plugin.yml" to "name: Rails")
    host.published["modrinth:rails@1"] = "Rails.jar" to bytes
    write("propel.toml", twoPlugins.replace("\"libs/Carts.jar\"", "\"modrinth:rails@1\""))
    gradle.nextMetadataFast = shop.copy(depend = listOf("Rails"))
    beginAndWatch()
    val blobs = cacheDir.resolve("blobs").toFile()
    blobs.deleteRecursively()
    assertEquals(
        listOf("reset", "install [], waiting [Rails]"),
        eventsOf { save(1, "added") }.ofServers().take(2),
    )
    blobs.listFiles()!!.forEach { it.writeText("broken") }
    assertEquals(
        listOf("reset", "install [], waiting [Rails]"),
        eventsOf { save(1, "another") }.ofServers().take(2),
    )
  }

  @Test
  fun `a file of a plugin that starts with the server makes another upper layer`() {
    beginAndWatch()
    serverWith("world/region/r.0.0.mca", "a house")
    val before = host.live!!
    val events = eventsOf { write("dev/lib.yml", "lib: 2 of them") }
    assertEquals(
        listOf(
            "spawn snp_1",
            "install [Lib.jar], waiting []",
            "checkpoint snp_3",
            "metadata",
            "reset snp_3",
            "install [], waiting [Carts]",
            "pushFiles",
            "refresh",
            "status ready",
            "kill",
        ),
        events.filter { it == "status ready" || it in events.ofServers() },
        "who was handed over does not wait for the end of the one that it was made in",
    )
    assertFalse(before.isUp)
    assertEquals("a house", serverHas()["world/region/r.0.0.mca"])
    assertEquals(1, host.servers.count { it.isUp })
    // And once more, as each of the two names is free again.
    round(WATCHING) { write("dev/lib.yml", "lib: 3, which is more") }
    assertEquals(1, host.servers.count { it.isUp })
  }

  @Test
  fun `only the snapshot that the session's server is from stays in memory`() {
    beginAndWatch()
    assertEquals(listOf("snp_1"), host.cooled.toList(), "the bottom layer, once the upper is there")
    round(WATCHING) { save(1, "added") }
    assertEquals(1, host.cooled.size, "the next server is from the same")
    round(WATCHING) { write("dev/lib.yml", "lib: 2 of them") }
    assertEquals(listOf("snp_1", "snp_2", "snp_1"), host.cooled.toList(), "nor the old upper one")
  }

  @Test
  fun `the bottom layer leaves the memory also when no upper one comes of it`() {
    host.checkpointProblem = Problem("internal", "it did not work")
    beginAndWatch()
    assertEquals(listOf("snp_1"), host.cooled.toList())
    assertEquals("snp_2", host.live?.snapshot)
  }

  @Test
  fun `a runtime that cannot be told, or does not want to hear it, is no problem`() {
    host.features = FakePropelHost.FIRECRACKER - Features.COOL
    beginAndWatch().stop()
    assertTrue(host.calls.none { it.endsWith("/cool") }, host.calls.toString())
    host.features = FakePropelHost.FIRECRACKER
    host.coolProblem = Problem("in_use", "the store is in use")
    host.expire("snp_2")
    beginAndWatch()
    assertTrue(host.calls.any { it.endsWith("/cool") }, host.calls.toString())
  }

  @Test
  fun `an upper layer that expired is made again`() {
    beginAndWatch()
    host.expire("snp_2")
    val events = eventsOf { save(1, "added") }
    assertTrue("checkpoint snp_3" in events, events.toString())
    assertFalse(events.any { it.startsWith("built") }, events.toString())
  }

  @Test
  fun `and one that Propel only calls usable is, too, also for the next reload`() {
    beginAndWatch().stop()
    host.expire("snp_2")
    host.seemUsable += "snp_2"
    assertTrue("checkpoint snp_3" in eventsOf { begin() })
    host.expire("snp_3")
    host.seemUsable += "snp_3"
    val events = eventsOf { save(1, "added") }
    assertTrue("checkpoint snp_4" in events, events.toString())
    assertEquals(1, host.recipes.size)
    assertEquals(1, host.servers.count { it.isUp })
  }

  // ── What is known of the bottom layer ───────────────────────────────

  @Test
  fun `the upper layer is made again without a build of the bottom one`() {
    beginAndWatch().stop()
    host.expire("snp_2")
    val events = eventsOf { begin() }
    assertEquals(
        listOf("spawn snp_1", "install [Lib.jar], waiting []", "checkpoint snp_3"),
        events.ofServers().take(3),
    )
    assertEquals(1, host.recipes.size)
    assertSaid("Snapshot built")
  }

  @Test
  fun `a bottom layer that expired is built again, and then known by its new id`() {
    beginAndWatch().stop()
    listOf("snp_1", "snp_2").forEach(host::expire)
    lateinit var session: Running
    val events = eventsOf { session = begin() }
    assertEquals(listOf("built snp_3", "spawn snp_3"), events.ofServers().take(2))
    session.stop()
    assertEquals(listOf("spawn snp_4"), eventsOf { begin() }.ofServers().take(1))
    assertEquals(2, host.recipes.size)
  }

  @Test
  fun `an upper layer that is there does without its bottom one`() {
    beginAndWatch().stop()
    host.expire("snp_1")
    assertEquals(listOf("spawn snp_2"), eventsOf { begin() }.ofServers().take(1))
  }

  @Test
  fun `on request, Propel is asked for the bottom layer in every session`() {
    beginAndWatch().stop()
    val events = eventsOf { begin(refreshBase = true) }
    assertEquals(listOf("found snp_1", "spawn snp_2"), events.ofServers().take(2))
  }

  @Test
  fun `a server that starts early is from the upper layer`() {
    beginAndWatch().stop()
    leaveBuildOf(shop.copy(depend = listOf("Carts")))
    gradle.duringBuild = { awaiting("early server") { "spawn snp_2" in host.events } }
    val events = eventsOf { begin() }
    assertEquals(
        listOf("spawn snp_2", "install [], waiting [Carts]", "pushFiles", "refresh"),
        events.ofServers(),
    )
    assertEquals("lines: 1", serverHas()["plugins/Shop/lines.yml"])
  }

  @Test
  fun `the early server takes whatever the build made of those that wait`() {
    beginAndWatch().stop()
    leaveBuildOf(shop.copy(depend = listOf("Carts")))
    gradle.duringBuild = {
      awaiting("early server") { "spawn snp_2" in host.events }
      gradle.duringBuild = {}
      carts("2")
      write("dev/lines.yml", "lines: 2 of them")
    }
    val events = eventsOf { begin() }
    assertEquals(
        listOf("spawn snp_2", "install [], waiting [Carts]"),
        events.ofServers().take(2),
    )
    assertEquals("lines: 2 of them", serverHas()["plugins/Shop/lines.yml"])
  }

  @Test
  fun `nothing is built or prepared for an early server`() {
    beginAndWatch().stop()
    host.expire("snp_2")
    leaveBuildOf(shop.copy(depend = listOf("Carts")))
    host.forgetCalls()
    gradle.duringBuild = {
      gradle.duringBuild = {}
      awaiting("look") { host.calls.any { it.startsWith("GET /v1/snapshots/dev-l1-") } }
      Thread.sleep(50) // In which a server would have come.
      assertEquals(emptyList<String>(), host.changes)
    }
    val events = eventsOf { begin() }
    assertEquals(listOf("spawn snp_1", "install [Lib.jar], waiting []"), events.ofServers().take(2))
  }

  @Test
  fun `a build that changes what is in the snapshot ends the early server`() {
    beginAndWatch().stop()
    leaveBuildOf(shop.copy(depend = listOf("Carts")))
    gradle.duringBuild = {
      awaiting("early server") { "spawn snp_2" in host.events }
      gradle.duringBuild = {}
      write("dev/lib.yml", "lib: 2 of them")
    }
    val events = eventsOf { begin() }
    assertEquals(
        listOf(
            "spawn snp_2",
            "kill",
            "spawn snp_1",
            "install [Lib.jar], waiting []",
            "checkpoint snp_3",
        ),
        events.ofServers().take(5),
    )
    assertEquals(1, host.servers.count { it.isUp })
  }

  // ── What goes wrong ─────────────────────────────────────────────────

  private fun assertBuiltAsAWhole(reason: String) {
    assertSaid("Built as a whole: $reason")
    val whole = recipe(1)
    assertEquals(PluginSource.Modrinth("lib", "2.0"), whole.plugins.first())
    assertEquals(false, whole.snapshot.bake)
    assertEquals(1, host.servers.count { it.isUp }, "the one it was tried in is gone")
    assertEquals(1, host.events.count { it == "kill" })
  }

  @Test
  fun `plugins that do not load late have a server start with them`() {
    host.behavior = FakeCompanion.Behavior(installProblem = "'Lib' did not enable")
    beginAndWatch()
    assertBuiltAsAWhole("'Lib' did not enable")
  }

  @Test
  fun `so has a checkpoint that fails, and the session does not try it again`() {
    host.checkpointProblem = Problem("restore_failed", "the successor is gone")
    beginAndWatch()
    assertBuiltAsAWhole("Propel took no checkpoint of the plugins: the successor is gone")
    assertTrue(host.live!!.companion!!.installed.isEmpty(), "Carts is in the snapshot")

    val events = eventsOf { save(1, "added") }
    assertFalse(events.any { it.startsWith("install") }, events.toString())
    assertTrue("reset" in events, "it goes on with what was built instead: $events")

    host.checkpointProblem = null
    write("propel.toml", "$twoPlugins\n[vm]\nvcpus = 1\n")
    awaiting("new layers") { host.events.any { it.startsWith("checkpoint") } }
  }

  @Test
  fun `another try is worth it once something in it is another`() {
    host.behavior = FakeCompanion.Behavior(installProblem = "'Lib' did not enable")
    beginAndWatch()
    host.behavior = FakeCompanion.Behavior()
    val events = eventsOf { write("dev/lib.yml", "lib: 2 of them") }
    assertTrue(events.any { it.startsWith("checkpoint") }, events.toString())
  }

  @Test
  fun `without room to prepare it in, the snapshot is built as a whole`() {
    host.room = 0
    round(WAITING) { begin() }
    assertSaid("Built as a whole: there is no room for a server to prepare it in")
    host.room = 1
    assertTrue(
        eventsOf { save(1, "added") }.any { it.startsWith("checkpoint") },
        "which says nothing about the plugins",
    )
  }

  @Test
  fun `and so has a Propel that knows no checkpoints`() {
    writeJar(
        file("libs/Lib.jar"),
        "plugin.yml" to "name: Lib\nload: STARTUP",
    )
    write("propel.toml", twoPlugins.replace("modrinth:lib@2.0", "libs/Lib.jar"))
    host.likeGvisor()
    beginAndWatch()
    assertSaid("Built as a whole: this Propel runtime takes no checkpoints")
    assertEquals(1, host.servers.count { it.isUp })
    assertTrue(host.calls.none { it.endsWith("/checkpoint") }, "nor is one asked for")
    assertEquals(1, host.events.count { it.startsWith("spawn") }, "nor a server started for it")
  }

  @Test
  fun `and one whose companion does not answer`() {
    host.behavior = FakeCompanion.Behavior(hidesCompanionPort = true)
    round(WAITING) { begin() }
    assertSaid("Built as a whole: Propel does not forward the companion's port")
    assertNull(host.live, "nor does it for the one that starts with the plugins")
  }

  @Test
  fun `a server that dies of the plugins is no more than one that refuses them`() {
    host.behavior = FakeCompanion.Behavior(diesOn = "installPlugins")
    beginAndWatch()
    assertBuiltAsAWhole("the server stopped as it loaded the plugins")
  }

  @Test
  fun `a successor that does not become the session's is replaced by a restored one`() {
    host.metadataProblem = Problem("in_use", "another checkpoint")
    beginAndWatch()
    val order = listOf("checkpoint snp_2", "kill", "spawn snp_2")
    assertEquals(order, host.events.filter { it in order })
    assertEquals(1, host.servers.count { it.isUp })
  }

  @Test
  fun `without room for both, the old server goes first`() {
    beginAndWatch()
    serverWith("world/region/r.0.0.mca", "a house")
    host.room = 1
    val events = eventsOf { write("dev/lib.yml", "lib: 2 of them") }
    assertSaid("There is no room for this beside the old server, which stops first")
    assertEquals(
        listOf("kill", "spawn snp_1", "install [Lib.jar], waiting []", "checkpoint snp_3"),
        events.ofServers().take(4),
    )
    assertNotSaid("Built as a whole")
    assertEquals("a house", serverHas()["world/region/r.0.0.mca"])
  }

  @Test
  fun `a server whose state cannot be saved stays, and the one for its place goes`() {
    host.behavior = FakeCompanion.Behavior(pullProblem = "the disk is full")
    beginAndWatch()
    val running = host.live!!
    round(WAITING) { write("dev/lib.yml", "lib: 2 of them") }
    assertTrue(running.isUp)
    assertEquals(listOf(running), host.servers.filter { it.isUp })
  }

  @Test
  fun `an end in the middle of it leaves no server behind`() {
    host.behavior = FakeCompanion.Behavior(ignores = "installPlugins")
    val session = begin()
    awaiting("installation") { host.events.any { it.startsWith("install") } }
    session.stop()
    assertNull(host.live)
  }

  @Test
  fun `nor does one while the server starts in which it is made`() {
    host.spawnAnswerGate = CountDownLatch(1)
    val session = begin()
    awaiting("builder") { "spawn snp_1" in host.events }
    session.stop()
    assertNull(host.live)
  }

  @Test
  fun `nor one while the snapshot of it is taken`() {
    host.checkpointAnswerGate = CountDownLatch(1)
    val session = begin()
    awaiting("checkpoint") { "checkpoint snp_2" in host.events }
    session.stop()
    assertNull(host.live)
  }

  @Test
  fun `a server that will not go keeps no other one`() {
    beginAndWatch()
    val old = host.live!!
    host.behavior = FakeCompanion.Behavior(ignores = "installPlugins")
    write("dev/lib.yml", "lib: 2 of them")
    awaiting("builder") { host.servers.size > 2 && host.events.last().startsWith("install [Lib") }
    val builder = host.live!!
    assertNotEquals(old.name, builder.name)
    host.immortal += listOf(old.id, old.name)
    endSessions()
    assertFalse(builder.isUp)
    assertSaid("Could not stop the server: it will not go")
  }

  @Test
  fun `what a session left behind goes with the next one, under whichever name`() {
    beginAndWatch()
    val left = host.live!!
    assertTrue(left.name.endsWith("-next"), left.name)
    host.immortal += listOf(left.id, left.name)
    running().stop()
    assertTrue(left.isUp)
    host.immortal.clear()

    beginAndWatch()
    assertFalse(left.isUp)
    assertEquals(1, host.servers.count { it.isUp })
  }

  @Test
  fun `a file that is gone is missed while the old server still runs`() {
    beginAndWatch()
    val old = host.live!!
    val events = eventsOf(WAITING) { file("dev/lines.yml").delete() }
    assertSaid("files.src: \"dev/lines.yml\" does not exist")
    assertTrue(old.isUp)
    assertFalse("pullDelta" in events, events.toString())

    round(WATCHING) { write("dev/lines.yml", "lines: back") }
    assertEquals("lines: back", serverHas()["plugins/Shop/lines.yml"])
  }

  @Test
  fun `a server that is gone by its reset takes no snapshot with it`() {
    beginAndWatch()
    host.resetProblem = Problem("not_found", "no such instance")
    val events = eventsOf { save(1, "added") }
    assertTrue("spawn snp_2" in events, events.toString())
    assertFalse(events.any { it.startsWith("checkpoint") }, events.toString())
  }

  // ── Other ways ──────────────────────────────────────────────────────

  @Test
  fun `on request, the snapshot is built as a whole, with the same plugins waiting in it`() {
    round(WATCHING) { begin(layered = false) }
    assertEquals(listOf("built snp_1", "spawn snp_1"), host.events.toList().ofServers().take(2))
    assertTrue(recipe(0).files.any { it.dest == ".propel-dev/waiting/Carts.jar" })
    assertNotSaid("Built as a whole")
  }

  @Test
  fun `what the recipe wants of its snapshot is said as the reason, whenever one is built`() {
    write("propel.toml", "$twoPlugins\n[snapshot]\nsettle = \"1s\"\n")
    beginAndWatch()
    assertSaid("Built as a whole: [snapshot] in propel.toml says how the server starts")
    assertEquals(listOf("built snp_1", "spawn snp_1"), host.events.toList().ofServers().take(2))
    val before = timesSaid("Built as a whole")
    round(WATCHING) { save(1, "added") }
    assertEquals(before, timesSaid("Built as a whole"), "the snapshot is the same")
    round(WATCHING) { carts("2") }
    assertTrue(timesSaid("Built as a whole") > before)
  }

  @Test
  fun `what it says about the first player is the bottom layer's`() {
    write("propel.toml", "$twoPlugins\n[snapshot]\nwarmup_join = false\n")
    beginAndWatch()
    assertNotSaid("Built as a whole")
    assertEquals(false, recipe(0).snapshot.warmupJoin)
  }

  @Test
  fun `a plugin that only a starting server loads is named as the reason`() {
    val lib = arrayOf("paper-plugin.yml" to "name: Lib\nload: STARTUP\nbootstrapper: a.B")
    host.published["modrinth:lib@2.0"] = "Lib.jar" to jarBytes(*lib)
    beginAndWatch()
    assertSaid("Built as a whole: only a starting server can load Lib.jar")
  }

  @Test
  fun `what to do about the reason is on a line of its own`() {
    write("propel.toml", twoPlugins.replace("paper@26.3", "paper@1.21.11"))
    beginAndWatch()
    assertSaid("Built as a whole: Paper first has to translate Carts.jar, again after each change")
    val advice = "If that plugin uses no server internals"
    assertTrue(screen.writes.any { it.startsWith("  $advice") }, screen.raw)
  }

  @Test
  fun `a project without other plugins plays on the bottom layer`() {
    write("propel.toml", RECIPE)
    gradle.nextMetadataFast = shop
    beginAndWatch()
    assertEquals(
        listOf("built snp_1", "spawn snp_1", "pushFiles", "generate"),
        host.events.toList().ofServers(),
    )
  }

  @Test
  fun `a build that is held back can still be ended`() {
    host.buildGate = CountDownLatch(1)
    val session = begin()
    awaiting("build") { host.recipes.isNotEmpty() }
    session.stop()
    assertTrue(host.servers.isEmpty())
  }

  private companion object {
    const val LIB = "name: Lib\nmain: a.Lib\napi-version: '1.21'\nload: STARTUP"
  }
}
