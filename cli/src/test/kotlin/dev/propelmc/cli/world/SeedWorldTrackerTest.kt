package dev.propelmc.cli.world

import dev.propelmc.cli.config.DevWorld
import dev.propelmc.cli.world.SeedWorldTracker.State
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class SeedWorldTrackerTest {

  @TempDir lateinit var temp: Path
  private val project
    get() = temp.resolve("project")

  private val state
    get() = project.resolve(".propel")

  private val digests
    get() = state.resolve("seed-world.sha256")

  private val seeded = DevWorld("dev", "fixtures/world", emptyMap())
  private val unseeded = seeded.copy(seedPath = null)

  @BeforeEach
  fun setUp() {
    write("fixtures/world/level.dat", "level")
    write("fixtures/world/region/r.0.0.mca", "blocks")
    write("fixtures/world/session.lock", "x")
    write("fixtures/world/region/.DS_Store", "x")
  }

  private fun write(path: String, text: String) {
    val file = project.resolve(path)
    Files.createDirectories(file.parent)
    Files.writeString(file, text)
  }

  private fun read(path: String) = Files.readString(project.resolve(path))

  // A new one each time, as each session has.
  private fun prepare(world: DevWorld = seeded) = SeedWorldTracker(project).prepare(world)

  // ── Seeding ─────────────────────────────────────────────────────────

  @Test
  fun `the first session copies the seed and remembers which it was`() {
    assertEquals(State.SEEDED, prepare())

    assertEquals("level", read(".propel/dev-world/dev/level.dat"))
    assertEquals("blocks", read(".propel/dev-world/dev/region/r.0.0.mca"))
    assertFalse(Files.exists(state.resolve("dev-world/dev/session.lock")))
    assertFalse(Files.exists(state.resolve("dev-world/dev/region/.DS_Store")))
    assertTrue(Regex("[0-9a-f]{64} {2}dev\n").matches(Files.readString(digests)))
  }

  @Test
  fun `later ones go on with the developer's world`() {
    prepare()
    write(".propel/dev-world/dev/region/r.0.0.mca", "built")

    assertEquals(State.KEPT, prepare())

    assertEquals("built", read(".propel/dev-world/dev/region/r.0.0.mca"))
  }

  @Test
  fun `a seed that changes is reported and never copied over it`() {
    prepare()
    write(".propel/dev-world/dev/level.dat", "mine")
    write("fixtures/world/level.dat", "new seed")

    assertEquals(State.DRIFTED, prepare())
    assertEquals(State.DRIFTED, prepare(), "it stays so until the developer resets the world")

    assertEquals("mine", read(".propel/dev-world/dev/level.dat"))
  }

  @Test
  fun `what a server leaves in the seed is no change`() {
    prepare()
    write("fixtures/world/session.lock", "y")
    write("fixtures/world/.DS_Store", "y")

    assertEquals(State.KEPT, prepare())
  }

  @Test
  fun `without a seed the server generates the world`() {
    assertEquals(State.NEW, prepare(unseeded))
    assertFalse(Files.exists(state.resolve("dev-world/dev")))
    assertFalse(Files.exists(digests))

    write(".propel/dev-world/dev/level.dat", "generated")
    assertEquals(State.KEPT, prepare(unseeded))
  }

  @Test
  fun `a recipe that gets or loses its seed has drifted`() {
    write(".propel/dev-world/dev/level.dat", "generated")
    assertEquals(State.DRIFTED, prepare(seeded))

    SeedWorldTracker(project).reset(seeded)
    assertEquals(State.DRIFTED, prepare(unseeded))
  }

  @Test
  fun `a dev world that somebody has emptied starts from the seed again`() {
    prepare()
    Files.delete(state.resolve("dev-world/dev/level.dat"))
    Files.delete(state.resolve("dev-world/dev/region/r.0.0.mca"))
    write(".propel/dev-world/dev/.DS_Store", "x")

    assertEquals(State.SEEDED, prepare())

    assertEquals("blocks", read(".propel/dev-world/dev/region/r.0.0.mca"))
    assertFalse(Files.exists(state.resolve("dev-world/dev/.DS_Store")))
  }

  @Test
  fun `a link to an empty directory is not replaced by the seed`() {
    assumeFalse(System.getProperty("os.name").startsWith("Windows"))
    val elsewhere = Files.createDirectories(temp.resolve("elsewhere"))
    Files.createDirectories(state.resolve("dev-world"))
    Files.createSymbolicLink(state.resolve("dev-world/dev"), elsewhere)

    val e = assertThrows(WorldException::class.java) { prepare() }

    assertTrue("link to an empty directory" in e.message!!, e.message)
    assertEquals(State.NEW, prepare(unseeded), "what a server generates can go there")
  }

  @Test
  fun `each dev world has a seed of its own`() {
    prepare()
    write("fixtures/other/level.dat", "other")
    val other = DevWorld("other", "fixtures/other", emptyMap())

    assertEquals(State.SEEDED, prepare(other))

    assertEquals(2, Files.readAllLines(digests).size)
    assertEquals(State.KEPT, prepare())
    assertEquals(State.KEPT, prepare(other))
  }

  @OptIn(ExperimentalPathApi::class)
  @Test
  fun `a dev world deleted by hand starts again`() {
    prepare()
    val world = state.resolve("dev-world/dev")
    world.deleteRecursively()
    assertEquals(State.SEEDED, prepare())

    world.deleteRecursively()
    assertEquals(State.NEW, prepare(unseeded))
    assertFalse(Files.exists(digests), "a world without a seed has no digest")
  }

  @Test
  fun `a seed is copied as it is, whatever a deleted world has left`() {
    write("fixtures/world/playerdata/x.dat", "in the seed")
    write(".propel/dev-world/@players/data/x.dat", "here")

    assertEquals(State.SEEDED, prepare())

    assertEquals("in the seed", read(".propel/dev-world/dev/playerdata/x.dat"))
    assertFalse(Files.exists(state.resolve("dev-world/@players/data")))
  }

  @Test
  fun `a digest file nobody can read counts as none`() {
    prepare()
    Files.writeString(digests, "garbage\n")

    assertEquals(State.DRIFTED, prepare())
  }

  @Test
  fun `one that an older Propel Dev has kept becomes a level of its own`() {
    prepare()
    write(".propel/dev-world/@players/data/x.dat", "here")
    write(".propel/dev-world/@nether/DIM-1/region/r.0.0.mca", "a portal")

    assertEquals(State.KEPT, prepare())

    assertEquals("here", read(".propel/dev-world/dev/playerdata/x.dat"))
    assertEquals("a portal", read(".propel/dev-world/dev/DIM-1/region/r.0.0.mca"))
  }

  // ── Reset ───────────────────────────────────────────────────────────

  @Test
  fun `a reset starts everything from the seed again`() {
    prepare()
    write(".propel/dev-world/dev/region/r.5.5.mca", "explored")
    write(".propel/dev-world/@players/data/x.dat", "here")
    write(".propel/dev-world/@plugins/Shop/config.yml", "a: 1")
    write(".propel/ops.json", "[]")
    write("fixtures/world/level.dat", "new seed")

    assertEquals(State.SEEDED, SeedWorldTracker(project).reset(seeded))

    assertEquals("new seed", read(".propel/dev-world/dev/level.dat"))
    assertEquals(
        listOf("dev"),
        Files.list(state.resolve("dev-world")).use { list ->
          list.map { it.fileName.toString() }.toList()
        },
    )
    assertTrue(Files.exists(state.resolve("ops.json")), "who may do what is not the world's")
    assertEquals(State.KEPT, prepare())
  }

  // ── Refusals ────────────────────────────────────────────────────────

  @Test
  fun `a seed that is not there, or no directory, is named`() {
    write("fixtures/file", "x")
    for (path in listOf("nowhere", "fixtures/file")) {
      val e = assertThrows(WorldException::class.java) { prepare(seeded.copy(seedPath = path)) }
      assertEquals("world.path: \"$path\" is not a directory in the project", e.message)
    }
  }

  @Test
  fun `a seed outside of the project is refused`() {
    assumeFalse(System.getProperty("os.name").startsWith("Windows"))
    val outside = Files.createDirectory(temp.resolve("outside"))
    Files.createSymbolicLink(project.resolve("linked"), outside)

    for (path in listOf("linked", "../outside")) {
      val e = assertThrows(WorldException::class.java) { prepare(seeded.copy(seedPath = path)) }
      assertTrue(e.message!!.contains("leads out of the project"), e.message)
    }
    assertFalse(Files.exists(digests))
  }

  @Test
  fun `a copy that was cut short is no dev world`() {
    write(".propel/dev-world/@seed/level.dat", "half")

    assertEquals(State.SEEDED, prepare())

    assertFalse(Files.exists(state.resolve("dev-world/@seed")))
    assertEquals("blocks", read(".propel/dev-world/dev/region/r.0.0.mca"))
  }

  @Test
  fun `a reset without the seed it needs throws nothing away`() {
    prepare()
    write(".propel/dev-world/dev/region/r.5.5.mca", "explored")
    val gone = seeded.copy(seedPath = "nowhere")

    assertThrows(WorldException::class.java) { SeedWorldTracker(project).reset(gone) }

    assertEquals("explored", read(".propel/dev-world/dev/region/r.5.5.mca"))
    assertEquals(State.KEPT, prepare())
  }
}
