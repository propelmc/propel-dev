package dev.propelmc.cli.session

import dev.propelmc.cli.config.RequestedMode
import dev.propelmc.cli.config.SnapshotTuning
import dev.propelmc.cli.propel.Snapshot
import dev.propelmc.cli.testing.FakeCompanion
import dev.propelmc.cli.testing.SessionTestBase
import dev.propelmc.cli.testing.freePort
import java.time.Instant
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** What a session says of the server that it runs, and of how that one started. */
internal class ServerLineTest : SessionTestBase() {
  override var tuning = SnapshotTuning()

  /** What was said in turn: a block of lines is written again with each line that it gets. */
  private fun lines() = screen.writes.filter { "Server:" in it }.distinct()

  @Test
  fun `the size is dev's own unless somebody says one, and the CPUs are Propel's`() {
    val size = "1.5 GiB (dev's default; [vm] memory_mib in propel.toml changes it)"
    beginAndWatch(port = freePort())
    assertFalse("vcpus" in host.recipes.last(), host.recipes.last())
    assertEquals("  ➜  Server:  paper@26.3#278 · $size, 4 CPUs", lines().single())

    val once = timesSaid("Server:")
    round(WATCHING) { save(1, "added") }
    assertEquals(once, timesSaid("Server:"), "the same server again is no news")

    round(WATCHING) { write("propel.toml", "$RECIPE[vm]\nmemory_mib = 3072\nvcpus = 1\n") }
    assertEquals("  ➜  Server:  paper@26.3#278 · 3.0 GiB, 1 CPU", lines().last())
  }

  @Test
  fun `a heap leaves the size to Propel, and the environment has a say in it`() {
    write("propel.toml", "$RECIPE[java]\nheap = \"1G\"\n")
    beginAndWatch().stop()
    assertTrue(lines().last().endsWith("#278 · 2.0 GiB, 4 CPUs"), lines().last())

    write("propel.toml", RECIPE)
    tuning = SnapshotTuning(memoryMib = 2560)
    beginAndWatch()
    assertTrue(lines().last().endsWith(" · 2.5 GiB (PROPEL_DEV_MEMORY_MIB), 4 CPUs"))
  }

  @Test
  fun `a server that was there already comes with its age`() {
    host.builtAt = "${Instant.now().minusSeconds(3 * 3600 + 12 * 60 + 30)}"
    beginAndWatch().stop()
    assertTrue(lines().none { "ago" in it }, "${lines()}")
    beginAndWatch()
    assertTrue(lines().last().endsWith(", 4 CPUs · snapshot from 3h12m ago"), lines().last())
  }

  @Test
  fun `an age that cannot be told is not told`() {
    val now = Instant.parse("2026-12-25T12:00:00Z")
    fun age(at: String, cached: Boolean = true) =
        ageLine(Snapshot("snp_1", cached = cached, createdAt = at), now)
    assertEquals(
        "snapshot from 2h ago",
        age("2026-12-25T10:00:00.123456789Z".replace(".123456789", "")),
    )
    assertEquals("snapshot from 1h59m ago", age("2026-12-25T10:00:00.123456789Z"))
    assertEquals("snapshot from 0s ago", age("2026-12-25T12:00:07Z"), "with a clock of its own")
    assertNull(age("2026-12-25T10:00:00Z", cached = false))
    assertNull(age(""))
  }

  // ── The server's own start, which a plugin is only part of natively ─────

  private val start =
      listOf(
          "[12:00:00 INFO]: Starting minecraft server version 26.3",
          "[12:00:01 INFO]: [Shop] Enabling Shop v1.0",
          "[12:00:01 ERROR]: Error occurred while enabling Shop v1.0 (Is it up to date?)",
          "java.lang.IllegalStateException: no money",
          "[12:00:02 ERROR]: [PaperVersionFetcher] Error while parsing version list",
          "java.net.UnknownHostException: fill.papermc.io",
          "[12:00:02 ERROR]: Could not load plugin 'shop-1.0.jar' in folder 'plugins'",
          "[12:00:03 INFO]: Done (3.4s)!",
      )

  /** What it says of the start as well, but may only come to once it is restored. */
  private val late =
      listOf(
          "[12:00:08 WARN]: Failed to connect",
          "com.mojang.authlib.exceptions.MinecraftClientException: Failed to read from https://…",
      )

  private fun beginNatively(verbose: Boolean = false, problem: String? = null) {
    write("build/libs/shop-1.0.jar", "a jar")
    host.behavior = FakeCompanion.Behavior(logged = start, loadProblem = problem)
    ui.verbose = verbose
    round(if (problem == null) WATCHING else WAITING) { begin(RequestedMode.NATIVE) }
    (late + "[12:00:09 INFO]: somebody joined").forEach(host.live!!::log)
    awaiting("line of the running server") { screen.writes.any { "somebody joined" in it } }
  }

  @Test
  fun `natively, what the server's start says of the plugin is shown, and no more`() {
    beginNatively()
    for (own in listOf("Enabling Shop", "Is it up to date?", "no money", "shop-1.0.jar")) {
      assertSaid(own)
    }
    val others = listOf("Starting minecraft", "version list", "fill.papermc.io", "Done (")
    (others + "Failed to connect" + "com.mojang").forEach(::assertNotSaid)
    assertTrue(lines().last().endsWith("#278 · 2.0 GiB, 4 CPUs"), "all of it is Propel's default")
  }

  @Test
  fun `natively, all of the server's start is shown if the plugin does not run`() {
    beginNatively(problem = "'Shop' did not enable")
    assertSaid("Shop did not load: IllegalStateException: no money")
    fun first(text: String) = screen.writes.indexOfFirst { text in it }
    val told = start.map { it.substringAfter("]: ") }
    for (line in told) assertEquals(1, timesSaid(line), line)
    assertEquals(told, told.sortedBy(::first))
  }

  @Test
  fun `also on a server that nobody can ask whether the plugin runs`() {
    write("propel.toml", RECIPE.replace("paper", "folia"))
    beginNatively()
    assertSaid("no money")
    assertNotSaid("Starting minecraft")
  }

  @Test
  fun `with -v, all of it is shown`() {
    beginNatively(verbose = true)
    listOf("Starting minecraft", "fill.papermc.io", "Done (").forEach(::assertSaid)
    listOf("Failed to connect", "com.mojang").forEach(::assertSaid)
  }

  @Test
  fun `and with a Propel that does not say where the start ends`() {
    host.tellsLogOffset = false
    beginNatively()
    assertSaid("Starting minecraft")
  }
}
