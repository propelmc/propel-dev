package dev.propelmc.companion

import dev.propelmc.companion.sync.Nbt
import dev.propelmc.companion.testing.WorldsServerMock
import java.io.File
import org.bukkit.Difficulty
import org.bukkit.WorldCreator
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.DisabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import org.mockbukkit.mockbukkit.MockBukkit

/**
 * Drives [WorldRefresher] directly against MockBukkit. The world container is a temp dir the tests
 * populate with (fake) world files — the refresher only checks for `level.dat` presence; actually
 * reading region files is the server's job and exercised by the real-server E2E.
 */
class WorldRefresherTest {

  @TempDir lateinit var container: File

  private lateinit var server: WorldsServerMock
  private lateinit var plugin: org.bukkit.plugin.java.JavaPlugin
  private lateinit var refresher: WorldRefresher

  @BeforeEach
  fun setUp() {
    server = MockBukkit.mock(WorldsServerMock(container))
    server.addDefaultWorld()
    plugin = MockBukkit.createMockPlugin("PropelDev")
    refresher = WorldRefresher(plugin, container)
  }

  @AfterEach
  fun tearDown() {
    MockBukkit.unmock()
  }

  private fun createWorldFiles(name: String) {
    File(container, name).mkdirs()
    File(container, "$name/level.dat").writeText("level")
  }

  // ── refresh guards ──────────────────────────────────────────────────

  @Test
  fun `a blank world name is refused`() {
    val outcome = refresher.refresh("")
    assertInstanceOf(WorldRefresher.Outcome.Failed::class.java, outcome)
  }

  @Test
  fun `the server's default world cannot be refreshed`() {
    createWorldFiles(WorldsServerMock.VOID)

    val outcome = refresher.refresh(WorldsServerMock.VOID)

    val failed = assertInstanceOf(WorldRefresher.Outcome.Failed::class.java, outcome)
    assertTrue(
        failed.message.contains("default world"),
        "the refusal must explain the void-only constraint; got: ${failed.message}",
    )
  }

  @Test
  fun `a refresh without synced world files is refused, naming the container`() {
    val outcome = refresher.refresh("devworld")

    val failed = assertInstanceOf(WorldRefresher.Outcome.Failed::class.java, outcome)
    assertTrue(
        failed.message.contains("world sync"),
        "the refusal must point at the missing sync; got: ${failed.message}",
    )
  }

  // ── refresh behavior ────────────────────────────────────────────────

  @Test
  fun `a first refresh loads the world as a secondary world`() {
    createWorldFiles("devworld")

    val outcome = refresher.refresh("devworld")

    val ok = assertInstanceOf(WorldRefresher.Outcome.Ok::class.java, outcome)
    assertEquals("devworld", ok.worldName)
    assertNotNull(server.getWorld("devworld"), "the world must be loaded")
    assertNotNull(server.getWorld(WorldsServerMock.VOID), "the default world must be untouched")
  }

  @Test
  fun `a project without a world gets a generated one`() {
    val creators = mutableListOf<WorldCreator>()
    val refresher =
        refresherWith(
            createWorld = {
              creators += it
              it.createWorld()
            }
        )

    val outcome = refresher.refresh("devworld", mapOf("level-seed" to "42"))

    assertInstanceOf(WorldRefresher.Outcome.Ok::class.java, outcome)
    assertEquals(42, creators.single().seed())
  }

  @Test
  fun `a generated world is as difficult as the server's own, and one with files as it was`() {
    val default = server.worlds.first()
    default.difficulty = Difficulty.HARD
    default.isHardcore = true
    createWorldFiles("devworld")

    refresher.refresh("fresh", generation = emptyMap())
    refresher.refresh("devworld")

    val fresh = checkNotNull(server.getWorld("fresh"))
    assertEquals(Difficulty.HARD to true, fresh.difficulty to fresh.isHardcore)
    val kept = checkNotNull(server.getWorld("devworld"))
    assertEquals(false, kept.isHardcore)
    assertTrue(kept.difficulty != Difficulty.HARD)
  }

  @Test
  fun `players come back to the refreshed world, where the server knows of such a thing`() {
    createWorldFiles("devworld")
    refresher.refresh("devworld")
    assertSame(server.getWorld("devworld"), server.respawnWorld)

    server.hasRespawnWorld = false
    assertInstanceOf(WorldRefresher.Outcome.Ok::class.java, refresher.refresh("devworld"))
  }

  @Test
  fun `a world that cannot be generated as asked is refused`() {
    val outcome = refresher.refresh("devworld", mapOf("level-type" to "terralith:overworld"))

    val failed = assertInstanceOf(WorldRefresher.Outcome.Failed::class.java, outcome)
    assertTrue(failed.message.contains("terralith:overworld"), failed.message)
  }

  @Test
  fun `a repeat refresh unloads the previous incarnation and loads a fresh one`() {
    createWorldFiles("devworld")

    assertInstanceOf(WorldRefresher.Outcome.Ok::class.java, refresher.refresh("devworld"))
    val first = server.getWorld("devworld")
    assertInstanceOf(WorldRefresher.Outcome.Ok::class.java, refresher.refresh("devworld"))
    val second = server.getWorld("devworld")

    assertNotNull(second)
    assertNotSame(first, second, "the previous incarnation must have been unloaded")
  }

  @Test
  fun `players standing in the previous incarnation are parked at the default spawn`() {
    val defaultWorld = server.worlds.first()
    createWorldFiles("devworld")
    refresher.refresh("devworld")
    val player = server.addPlayer()
    player.teleport(server.getWorld("devworld")!!.spawnLocation)

    val outcome = refresher.refresh("devworld")

    assertInstanceOf(WorldRefresher.Outcome.Ok::class.java, outcome)
    assertEquals(
        defaultWorld,
        player.location.world,
        "the player must have been parked in the default world so the unload could proceed",
    )
  }

  private fun writeUid(worldName: String, uuid: java.util.UUID) {
    java.io.DataOutputStream(File(container, "$worldName/uid.dat").outputStream()).use {
      it.writeLong(uuid.mostSignificantBits)
      it.writeLong(uuid.leastSignificantBits)
    }
  }

  @Test
  fun `a uid dat colliding with a loaded world is deleted so a fresh UUID is minted`() {
    val defaultWorld = server.worlds.first()
    createWorldFiles("devworld")
    writeUid("devworld", defaultWorld.uid) // cloned from the live world — same UUID

    val outcome = refresher.refresh("devworld")

    assertInstanceOf(WorldRefresher.Outcome.Ok::class.java, outcome)
    assertFalse(
        File(container, "devworld/uid.dat").exists(),
        "the colliding uid.dat must be removed so the server mints a fresh world UUID",
    )
  }

  @Test
  fun `a non-colliding uid dat is kept — the refreshed world keeps its stable UUID`() {
    createWorldFiles("devworld")
    writeUid("devworld", java.util.UUID.randomUUID())

    assertInstanceOf(WorldRefresher.Outcome.Ok::class.java, refresher.refresh("devworld"))
    assertTrue(File(container, "devworld/uid.dat").exists())
  }

  @Test
  fun `an unreadable uid dat is deleted rather than handed to the server`() {
    createWorldFiles("devworld")
    File(container, "devworld/uid.dat").writeBytes(byteArrayOf(1, 2, 3)) // truncated

    assertInstanceOf(WorldRefresher.Outcome.Ok::class.java, refresher.refresh("devworld"))
    assertFalse(File(container, "devworld/uid.dat").exists())
  }

  // ── From Minecraft 26 on ────────────────────────────────────────────

  /** The same server with worlds as dimensions, which have no `level.dat` of their own. */
  private fun modernServer(): WorldRefresher {
    MockBukkit.unmock()
    server = MockBukkit.mock(WorldsServerMock(container, modern = true))
    server.addDefaultWorld()
    plugin = MockBukkit.createMockPlugin("PropelDev")
    return WorldRefresher(plugin, container)
  }

  private fun dimension(name: String) =
      File(container, "${WorldsServerMock.VOID}/dimensions/minecraft/$name")

  @Test
  fun `a dimension without a level dat is loaded where it is`() {
    val refresher = modernServer()
    File(dimension("devworld"), "region").mkdirs()

    assertInstanceOf(WorldRefresher.Outcome.Ok::class.java, refresher.refresh("devworld"))
  }

  @Test
  fun `a world of the old layout is left for the server to import`() {
    val refresher = modernServer()
    createWorldFiles("devworld")

    assertInstanceOf(WorldRefresher.Outcome.Ok::class.java, refresher.refresh("devworld"))
    assertEquals(dimension("devworld"), server.getWorld("devworld")?.worldFolder)
    assertFalse(File(container, "devworld").exists())
  }

  @Test
  fun `a dimension whose UUID is taken is loaded under a new one`() {
    modernServer()
    val uuid = File(dimension("devworld"), "data/paper/metadata.dat")
    uuid.parentFile.mkdirs()
    uuid.writeText("the UUID of another world")
    var attempts = 0
    // As the server does it: null, with a line on the console.
    val refresher =
        refresherWith(
            createWorld = {
              attempts++
              if (uuid.exists()) null else it.createWorld()
            }
        )

    assertInstanceOf(WorldRefresher.Outcome.Ok::class.java, refresher.refresh("devworld"))
    assertEquals(2, attempts)
  }

  @Test
  fun `warmup deletes the dimension it made and one left over`() {
    val refresher = modernServer()
    val dir = dimension(WorldRefresher.WARMUP_WORLD_NAME)
    File(dir, "region").mkdirs()
    File(dir, "region/r.0.0.mca").writeText("stale")

    assertInstanceOf(WorldRefresher.Outcome.Ok::class.java, refresher.warmup())

    assertFalse(dir.exists())
  }

  // ── warmup ──────────────────────────────────────────────────────────

  @Test
  fun `warmup loads and unloads a throwaway world and deletes its directory`() {
    val outcome = refresher.warmup()

    assertInstanceOf(WorldRefresher.Outcome.Ok::class.java, outcome)
    assertNull(
        server.getWorld(WorldRefresher.WARMUP_WORLD_NAME),
        "the warmup world must not stay loaded",
    )
    assertFalse(
        File(container, WorldRefresher.WARMUP_WORLD_NAME).exists(),
        "the warmup world's directory must be deleted",
    )
  }

  @Test
  fun `warmup loads what it saved, one chunk each time`() {
    val unloads = mutableListOf<Pair<Boolean, Boolean>>()
    val refresher =
        refresherWith(
            unloadWorld = { world, save ->
              unloads += world.isChunkLoaded(0, 0) to save
              server.unloadWorld(world, save)
            }
        )

    assertInstanceOf(WorldRefresher.Outcome.Ok::class.java, refresher.warmup())

    assertEquals(listOf(true to true, true to false), unloads)
  }

  @Test
  fun `a warmup world that does not load again is cleared away`() {
    var loads = 0
    val refresher = refresherWith(createWorld = { if (loads++ == 0) it.createWorld() else null })

    assertInstanceOf(WorldRefresher.Outcome.Failed::class.java, refresher.warmup())

    assertFalse(File(container, WorldRefresher.WARMUP_WORLD_NAME).exists())
  }

  @Test
  fun `warmup clears a leftover directory from a crashed run before loading`() {
    val leftover = File(container, WorldRefresher.WARMUP_WORLD_NAME)
    File(leftover, "region").mkdirs()
    File(leftover, "region/r.0.0.mca").writeText("stale")

    val outcome = refresher.warmup()

    assertInstanceOf(WorldRefresher.Outcome.Ok::class.java, outcome)
    assertFalse(leftover.exists())
  }

  // ── Server refusals ─────────────────────────────────────────────────
  // MockBukkit always succeeds, so the refusal branches are only reachable through the
  // createWorld/unloadWorld seams.

  /** A refresher whose world calls are scripted rather than delegated to MockBukkit. */
  private fun refresherWith(
      createWorld: (WorldCreator) -> org.bukkit.World? = { it.createWorld() },
      unloadWorld: (org.bukkit.World, Boolean) -> Boolean = { w, save ->
        server.unloadWorld(w, save)
      },
  ) = WorldRefresher(plugin, container, createWorld, unloadWorld)

  @Test
  fun `a refresh whose world the server refuses to load fails with the real cause`() {
    createWorldFiles("devworld")

    val outcome = refresherWith(createWorld = { null }).refresh("devworld")

    val failed = assertInstanceOf(WorldRefresher.Outcome.Failed::class.java, outcome)
    assertTrue(failed.message.contains("refused to load world 'devworld'"), failed.message)
  }

  @Test
  fun `a refresh whose previous incarnation will not unload fails instead of loading a second`() {
    createWorldFiles("devworld")
    assertInstanceOf(WorldRefresher.Outcome.Ok::class.java, refresher.refresh("devworld"))
    val stuck = server.getWorld("devworld")

    val outcome = refresherWith(unloadWorld = { _, _ -> false }).refresh("devworld")

    val failed = assertInstanceOf(WorldRefresher.Outcome.Failed::class.java, outcome)
    assertTrue(failed.message.contains("could not unload"), failed.message)
    assertSame(
        stuck,
        server.getWorld("devworld"),
        "a refused unload must leave the previous incarnation in place, not stack a second one",
    )
  }

  @Test
  fun `a warmup the server refuses to load fails with the real cause`() {
    val outcome = refresherWith(createWorld = { null }).warmup()

    val failed = assertInstanceOf(WorldRefresher.Outcome.Failed::class.java, outcome)
    assertTrue(failed.message.contains("refused to load the warmup world"), failed.message)
  }

  @Test
  fun `a warmup that loads but will not unload is reported failed, not silently ok`() {
    val outcome = refresherWith(unloadWorld = { _, _ -> false }).warmup()

    val failed = assertInstanceOf(WorldRefresher.Outcome.Failed::class.java, outcome)
    assertTrue(failed.message.contains("could not unload the warmup world"), failed.message)
  }

  // ── The settings of a level from elsewhere ──────────────────────────

  private fun keepLevelDat(write: (File) -> Unit) {
    val file = LevelDat.keptIn(container)
    file.parentFile.mkdirs()
    write(file)
  }

  private fun isPeaceful(name: String, hasSettings: Boolean, write: (File) -> Unit): Boolean {
    MockBukkit.unmock()
    server = MockBukkit.mock(WorldsServerMock(container, modern = true))
    server.addDefaultWorld()
    plugin = MockBukkit.createMockPlugin("PropelDev")
    val world = File(container, "${WorldsServerMock.VOID}/dimensions/minecraft/$name")
    File(world, "region").mkdirs()
    if (hasSettings) {
      File(world, "data/paper/level_overrides.dat").apply { parentFile.mkdirs() }.writeText("x")
    }
    keepLevelDat(write)
    val outcome = WorldRefresher(plugin, container).refresh(name)
    assertInstanceOf(WorldRefresher.Outcome.Ok::class.java, outcome)
    return server.getWorld(name)!!.difficulty == Difficulty.PEACEFUL
  }

  @Test
  fun `a world that Paper has never had takes its settings from its level_dat`() {
    val peaceful = { file: File ->
      val settings = mapOf("difficulty" to "peaceful")
      file.outputStream().use { out ->
        Nbt.write(mapOf("Data" to mapOf("difficulty_settings" to settings)), out)
      }
    }
    assertTrue(isPeaceful("vanilla", hasSettings = false, peaceful))
    assertFalse(isPeaceful("papers", hasSettings = true, peaceful), "its own are newer")
    assertFalse(isPeaceful("damaged", hasSettings = false) { it.writeText("no such file") })
  }

  // ── Deletion retry chain ────────────────────────────────────────────

  /**
   * A refresher whose world "load" also drops a region file into the warmup directory and revokes
   * write on its parent — a file inside a non-writable directory cannot be unlinked, which is the
   * observable shape of Paper's async chunk I/O still holding the tree when the delete runs.
   * MockBukkit creates no directories of its own, so the test writes the tree itself.
   */
  private fun refresherWithUndeletableWarmupDir(region: File) =
      WorldRefresher(
          plugin,
          container,
          createWorld = { creator ->
            creator.createWorld()!!.also {
              region.mkdirs()
              File(region, "r.0.0.mca").writeText("late write")
              region.setWritable(false)
            }
          },
      )

  @Test
  @DisabledOnOs(OS.WINDOWS) // the setup revokes POSIX write permission to force a delete failure
  fun `a warmup directory that cannot be deleted yet is retried until it goes away`() {
    val dir = File(container, WorldRefresher.WARMUP_WORLD_NAME)
    val region = File(dir, "region")

    val outcome = refresherWithUndeletableWarmupDir(region).warmup()

    assertInstanceOf(WorldRefresher.Outcome.Ok::class.java, outcome)
    assertTrue(dir.exists(), "the synchronous delete must have failed, arming the retry")

    region.setWritable(true) // the transient condition clears...
    server.scheduler.performTicks(DELETE_RETRY_TICKS) // ...and the scheduled retry runs
    server.scheduler.waitAsyncTasksFinished()

    assertFalse(dir.exists(), "the retry chain must remove the directory once it can")
  }

  @Test
  @DisabledOnOs(OS.WINDOWS)
  fun `a warmup directory that never becomes deletable exhausts the retries without throwing`() {
    val dir = File(container, WorldRefresher.WARMUP_WORLD_NAME)
    val region = File(dir, "region")

    assertInstanceOf(
        WorldRefresher.Outcome.Ok::class.java,
        refresherWithUndeletableWarmupDir(region).warmup(),
    )
    // Far more ticks than the 10 retries need: the chain must terminate, not retry forever.
    server.scheduler.performTicks(DELETE_RETRY_TICKS * 20)
    server.scheduler.waitAsyncTasksFinished()

    assertTrue(dir.exists(), "nothing could delete it — and that is survivable, not fatal")
    region.setWritable(true) // so @TempDir cleanup can run
  }

  private companion object {
    /** Comfortably past one scheduled retry delay (10 ticks). */
    const val DELETE_RETRY_TICKS = 30L
  }
}
