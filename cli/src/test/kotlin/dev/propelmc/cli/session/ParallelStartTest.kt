package dev.propelmc.cli.session

import dev.propelmc.cli.commands.CommandFailed
import dev.propelmc.cli.config.RequestedMode
import dev.propelmc.cli.gradle.MetadataResult
import dev.propelmc.cli.gradle.ProjectMetadata
import dev.propelmc.cli.propel.Features
import dev.propelmc.cli.testing.FakeCompanion
import dev.propelmc.cli.testing.FakePropelHost
import dev.propelmc.cli.testing.FakePropelHost.Problem
import dev.propelmc.cli.testing.SessionTestBase
import dev.propelmc.cli.testing.freePort
import dev.propelmc.cli.testing.jarBytes
import dev.propelmc.cli.testing.writeJar
import java.util.concurrent.CountDownLatch
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Sessions whose first server starts while Gradle still compiles, as the one before suggests. */
internal class ParallelStartTest : SessionTestBase() {

  /** How much the session before drew, which says the same things as the next one. */
  private var drawnBefore = 0
  private val drawn
    get() = screen.writes.drop(drawnBefore)

  /** Leaves everything there that the next session needs for an early server. */
  private fun runOnce(metadata: ProjectMetadata = shop, layered: Boolean = true) {
    gradle.nextMetadataFast = metadata
    beginAndWatch(layered = layered).also { serverWith("world/region/r.0.0.mca", "a house") }.stop()
    leaveBuildOf(metadata)
    forget()
  }

  private fun forget() {
    host.events.clear()
    host.forgetCalls()
    drawnBefore = screen.writes.size
  }

  /** Has the next build take until the early server runs, and then do [andThen]. */
  private fun whileItStarts(andThen: () -> Unit = {}) {
    gradle.duringBuild = {
      gradle.duringBuild = {}
      awaiting("early server") { "spawn snp_1" in host.events }
      andThen()
    }
  }

  /** Has the next build take as long as a guess does, which comes to nothing. */
  private fun whileNothingStarts(look: String? = "GET /v1/snapshots/snp_1") {
    gradle.duringBuild = {
      gradle.duringBuild = {}
      if (look != null) awaiting("look") { look in host.calls }
      Thread.sleep(50) // In which a server would have come.
      assertNull(host.live)
      assertTrue(host.calls.none { "POST" in it || "DELETE" in it }, host.calls.toString())
    }
  }

  private fun servers() = host.events.filter { it == "kill" || it.startsWith("spawn") }

  private fun builds() = host.calls.count { it == "POST /v1/snapshots" }

  private fun assertOneServer() = assertEquals(1, host.servers.count { it.isUp })

  // ── The right guess ─────────────────────────────────────────────────

  @Test
  fun `the early server becomes the session's`() {
    runOnce()
    whileItStarts()
    val running = beginAndWatch()
    assertEquals(
        listOf("spawn snp_1", "pushFiles", "refresh", "load", "deployComplete", "status ready"),
        host.events.toList(),
    )
    assertEquals(0, builds(), "Propel was only asked whether it has the snapshot")
    assertEquals("world", host.live!!.metadata!!.get("dev_world").asString)
    assertEquals("a house", serverHas()["world/region/r.0.0.mca"])
    val said =
        listOf("Build succeeded", "Base snapshot found", "Server started", "Shop loaded").map { text
          ->
          drawn.indexOfFirst { text in it }
        }
    assertTrue(said.all { it >= 0 } && said == said.sorted(), "$said:\n${screen.raw}")

    assertTrue("reset" in eventsOf { save(1, "added") })
    running.stop()
    assertNull(host.live)
    assertTrue(host.events.none { it.startsWith("removed") }, "the next one starts from it, too")
  }

  @Test
  fun `a server that is still on its way is waited for`() {
    runOnce()
    host.spawnAnswerGate = CountDownLatch(1)
    whileItStarts()
    round(WATCHING) {
      begin()
      awaiting("wait for the server") { drawn.any { "Starting the server" in it } }
      host.spawnAnswerGate.countDown()
    }
    assertEquals(listOf("spawn snp_1"), servers())
  }

  @Test
  fun `players join it where they join any other`() {
    runOnce()
    whileItStarts()
    val port = freePort()
    beginAndWatch(port = port)
    assertSaid("127.0.0.1:$port")
    assertEquals(listOf("spawn snp_1"), servers())
  }

  @Test
  fun `what an earlier session left behind goes first`() {
    runOnce()
    val running = beginAndWatch()
    host.killProblem = Problem("internal", "it will not go")
    running.stop()
    host.killProblem = null
    val left = host.live!!
    forget()
    whileItStarts()
    beginAndWatch()
    assertEquals(listOf("kill", "spawn snp_1"), servers())
    assertFalse(left.isUp)
    assertOneServer()
  }

  @Test
  fun `and one that still has the name when its end was answered makes way`() {
    runOnce()
    val running = beginAndWatch()
    host.killProblem = Problem("internal", "it will not go")
    running.stop()
    host.killProblem = null
    val left = host.live!!
    forget()
    host.isSlowToKill = true
    whileItStarts()
    beginAndWatch()
    assertEquals(listOf("kill", "replace", "spawn snp_1"), host.events.take(3))
    assertFalse(left.isUp)
    assertOneServer()
    host.isSlowToKill = false
  }

  // ── Plugins that wait ───────────────────────────────────────────────

  private val onOthers by lazy { shop.copy(softdepend = listOf("Vault", "LuckPerms")) }

  private fun writePlugins() {
    writeJar(file("libs/Vault.jar"), "plugin.yml" to "name: Vault")
    host.published["modrinth:luckperms@5.5.71"] =
        "LuckPerms-5.5.71.jar" to jarBytes("plugin.yml" to "name: LuckPerms")
    write(
        "propel.toml",
        "plugins = [\"libs/Vault.jar\", \"modrinth:luckperms@5.5.71\"]\n$RECIPE",
    )
  }

  @Test
  fun `plugins that wait, from here and from elsewhere, are in a server that starts once`() {
    writePlugins()
    runOnce(onOthers, layered = false)
    val recipe = host.recipes.single()
    assertTrue("bake = false" in recipe, recipe)
    for (jar in listOf("Vault.jar", "LuckPerms-5.5.71.jar", "plugins.json")) {
      assertTrue("dest = \".propel-dev/waiting/$jar\"" in recipe, recipe)
    }
    assertFalse("modrinth" in recipe, recipe)

    whileItStarts()
    beginAndWatch(layered = false)
    assertEquals(listOf("spawn snp_1"), servers())
    val asked = host.calls.filterNot { "/instances" in it }
    val needed = setOf("GET /v1/health", "GET /v1/snapshots/snp_1")
    assertEquals(needed, asked.toSet(), "everything else is here")
  }

  @Test
  fun `a Propel that cannot tell what a plugin is has its server start twice`() {
    writePlugins()
    host.features = FakePropelHost.FIRECRACKER - Features.PLUGINS_RESOLVE
    runOnce(onOthers)
    val recipe = host.recipes.single()
    assertTrue("bake = true" in recipe, recipe)
    assertTrue("modrinth:luckperms@5.5.71" in recipe, recipe)

    whileNothingStarts(look = null)
    beginAndWatch()
    assertEquals(listOf("found snp_1", "spawn snp_1"), host.events.take(2))
  }

  @Test
  fun `a jar that the build has changed takes another server`() {
    writePlugins()
    runOnce(onOthers, layered = false)
    whileItStarts { writeJar(file("libs/Vault.jar"), "plugin.yml" to "name: Vault\nversion: 2") }
    beginAndWatch(layered = false)
    assertEquals(listOf("spawn snp_1", "kill", "spawn snp_2"), servers())
    assertOneServer()
  }

  // ── The wrong guess ─────────────────────────────────────────────────

  @Test
  fun `a build that needs another server ends the early one`() {
    writePlugins()
    runOnce(layered = false)
    gradle.nextMetadataFast = shop.copy(softdepend = listOf("Vault"))
    whileItStarts()
    beginAndWatch(layered = false)
    assertEquals(listOf("spawn snp_1", "kill", "spawn snp_2"), servers())
    assertOneServer()
  }

  @Test
  fun `and so does one that fails, of which nobody hears`() {
    runOnce()
    gradle.compiles = false
    whileItStarts { host.live!!.log("[12:00:00 INFO]: an early word") }
    round(WAITING) { begin() }
    assertEquals(listOf("spawn snp_1", "kill"), servers())
    for (text in listOf("an early word", "Server started", "Base snapshot")) {
      assertTrue(drawn.none { text in it }, screen.raw)
    }
    gradle.compiles = true
    round(WATCHING) { save(body = 2) }
    assertOneServer()
  }

  @Test
  fun `also while Propel has yet to say that the server is there`() {
    runOnce()
    host.spawnAnswerGate = CountDownLatch(1)
    gradle.compiles = false
    whileItStarts()
    round(WAITING) { begin() }
    assertEquals(listOf("spawn snp_1", "kill"), servers())
    assertNull(host.live)
  }

  @Test
  fun `a project without the Gradle plugin keeps no early server`() {
    runOnce()
    gradle.nextMetadataFastResult = MetadataResult.NoPlugin
    whileItStarts()
    val running = begin()
    running.thread.join(5_000)
    assertTrue(running.failure is CommandFailed)
    assertNull(host.live)
  }

  @Test
  fun `a state that cannot be made ready ends it too`() {
    runOnce()
    write("propel.toml", "$RECIPE[world]\npath = \"seed\"\n")
    whileItStarts()
    round(WAITING) { begin() }
    assertEquals(listOf("spawn snp_1", "kill"), servers())
  }

  @Test
  fun `a stop while Gradle compiles leaves no server behind`() {
    runOnce()
    val building = CountDownLatch(1)
    whileItStarts {
      building.countDown()
      awaiting("cancel") { "cancel" in gradle.calls }
    }
    val running = begin()
    building.await()
    running.stop()
    assertNull(running.failure)
    assertNull(host.live)
    assertEquals(listOf("spawn snp_1", "kill"), servers())
  }

  @Test
  fun `nor does one while the session waits for the server`() {
    runOnce()
    host.spawnAnswerGate = CountDownLatch(1)
    whileItStarts()
    val running = begin()
    awaiting("wait for the server") { drawn.any { "Starting the server" in it } }
    running.stop()
    assertNull(running.failure)
    assertNull(host.live)
  }

  @Test
  fun `nor one while Propel is asked for the snapshot, and none comes after it`() {
    runOnce()
    host.lookGate = CountDownLatch(1)
    val building = CountDownLatch(1)
    gradle.duringBuild = {
      awaiting("look") { "GET /v1/snapshots/snp_1" in host.calls }
      building.countDown()
      awaiting("cancel") { "cancel" in gradle.calls }
    }
    val running = begin()
    building.await()
    running.stop()
    host.lookGate.countDown()
    assertNull(running.failure)
    assertEquals(emptyList<String>(), servers())
    assertTrue(host.calls.none { it == "POST /v1/instances" }, host.calls.toString())
  }

  @Test
  fun `a Propel that goes with the early server is none of the user's worries`() {
    runOnce()
    gradle.compiles = false
    whileItStarts { host.close() }
    round(WAITING) { begin() }
    assertTrue(drawn.none { "Could not stop the server" in it }, screen.raw)
  }

  @Test
  fun `but a server that it will not end is said`() {
    runOnce()
    gradle.compiles = false
    whileItStarts { host.killProblem = Problem("internal", "it will not go") }
    round(WAITING) { begin() }
    host.killProblem = null
    assertTrue(drawn.any { "Could not stop the server: it will not go" in it }, screen.raw)
  }

  // ── What does not work early ────────────────────────────────────────

  @Test
  fun `a refused early server is started again in its time`() {
    runOnce()
    host.spawnProblem = Problem("capacity_exhausted", "no memory")
    gradle.duringBuild = {
      awaiting("refusal") { "POST /v1/instances" in host.calls }
      Thread.sleep(50) // For its answer to have been written.
      host.spawnProblem = null
    }
    beginAndWatch()
    assertEquals(listOf("spawn snp_1"), servers())
    assertEquals(0, builds())
    assertTrue(drawn.none { "no memory" in it }, screen.raw)
  }

  @Test
  fun `a snapshot that goes while the early server starts is made again`() {
    runOnce()
    whileItStarts {
      host.live!!.end()
      host.expire("snp_1")
    }
    beginAndWatch()
    assertEquals("built snp_2", host.events.first { "snp_2" in it })
    assertEquals(listOf("spawn snp_1", "spawn snp_2"), servers())
    assertOneServer()
  }

  @Test
  fun `an early server that cannot be used is replaced by another one`() {
    runOnce()
    host.behavior = FakeCompanion.Behavior(protocolVersion = 1)
    whileItStarts { host.behavior = FakeCompanion.Behavior() }
    beginAndWatch()
    assertEquals(listOf("spawn snp_1", "kill", "spawn snp_1"), servers())
    assertOneServer()
  }

  // ── No guess at all ─────────────────────────────────────────────────

  @Test
  fun `nothing is built for a guess`() {
    runOnce()
    host.expire("snp_1")
    whileNothingStarts()
    beginAndWatch()
    assertEquals(listOf("built snp_2", "spawn snp_2"), host.events.take(2))
  }

  @Test
  fun `a cache that is gone or broken costs the early start alone`() {
    runOnce()
    for (text in listOf(null, "{\"broken")) {
      cacheDir.resolve("snapshots.json").toFile().run {
        if (text == null) delete() else writeText(text)
      }
      forget()
      whileNothingStarts(look = null)
      beginAndWatch().stop()
      assertEquals(listOf("found snp_1", "spawn snp_1"), host.events.take(2))
    }
  }

  @Test
  fun `no server starts early where nothing is known, or where nobody wants it`() {
    runOnce()
    val others =
        mapOf<String, () -> Running>(
            "without a last build" to
                {
                  file("build/propel/metadata.json").delete()
                  begin()
                },
            "after one that was cut short" to
                {
                  write("build/propel/metadata.json", "{\"jarPath\": \"bui")
                  begin()
                },
            "on request" to
                {
                  leaveBuildOf(shop)
                  begin(parallelStart = false)
                },
            "for a plugin that loaded natively" to
                {
                  leaveBuildOf(shop.copy(startsEarly = true))
                  begin()
                },
        )
    for ((case, start) in others) {
      forget()
      whileNothingStarts(look = null)
      lateinit var running: Running
      round(WATCHING) { running = start() }
      assertEquals("spawn snp_1", host.events.first(), case)
      running.stop()
    }
  }

  @Test
  fun `only the first round guesses`() {
    runOnce()
    whileItStarts()
    beginAndWatch()
    round(WAITING) { host.live!!.end() }
    whileNothingStarts(look = null)
    forget()
    round(WATCHING) { press('s') }
    assertTrue(host.calls.none { it == "GET /v1/snapshots/snp_1" }, host.calls.toString())
    assertEquals("spawn snp_1", host.events.first { it.startsWith("spawn") })
  }

  @Test
  fun `a native session remembers no snapshot, as there is another one for every build`() {
    write("build/libs/shop-1.0.jar", "a jar")
    beginAndWatch(RequestedMode.NATIVE).stop()
    assertFalse(cacheDir.resolve("snapshots.json").toFile().exists())
  }
}
