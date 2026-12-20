package dev.propelmc.cli.world

import java.nio.file.AccessDeniedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.time.Instant
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test

/** What is where in a world that is kept, and how one of another layout is converted. */
class StoreLayoutTest : DevWorldStoreTestBase() {

  /** What a server from 26 on sends of a world that somebody has played in. */
  private val modern =
      mapOf(
          "level.dat" to "level",
          "world/region/r.0.0.mca" to "a house",
          "nether/region/r.0.0.mca" to "a portal",
          "the_end/region/r.0.0.mca" to "a city",
          "players/data/a.dat" to "here",
      )

  private val modernTree =
      mapOf(
          "dev-world/dev/dimensions/minecraft/overworld/region/r.0.0.mca" to "a house",
          "dev-world/dev/dimensions/minecraft/the_end/region/r.0.0.mca" to "a city",
          "dev-world/dev/dimensions/minecraft/the_nether/region/r.0.0.mca" to "a portal",
          "dev-world/dev/level.dat" to "level",
          "dev-world/dev/players/data/a.dat" to "here",
      )

  /** The same from a server up to 1.21. */
  private val legacy =
      mapOf(
          "world/level.dat" to "level",
          "world/region/r.0.0.mca" to "a house",
          "nether/level.dat" to "Bukkit's",
          "nether/DIM-1/region/r.0.0.mca" to "a portal",
          "the_end/DIM1/region/r.0.0.mca" to "a city",
          "players/data/a.dat" to "here",
          "players/stats/a.json" to "{}",
          "players/advancements/a.json" to "{}",
      )

  private val legacyTree =
      mapOf(
          "dev-world/@bukkit/dev/nether/level.dat" to "Bukkit's",
          "dev-world/dev/DIM-1/region/r.0.0.mca" to "a portal",
          "dev-world/dev/DIM1/region/r.0.0.mca" to "a city",
          "dev-world/dev/advancements/a.json" to "{}",
          "dev-world/dev/level.dat" to "level",
          "dev-world/dev/playerdata/a.dat" to "here",
          "dev-world/dev/region/r.0.0.mca" to "a house",
          "dev-world/dev/stats/a.json" to "{}",
      )

  private fun content(scope: SyncScope = this.scope) =
      store().files(scope).mapValues { Files.readString(it.value) }

  @Test
  fun `what a server sends makes up a level as Minecraft has it`() {
    for ((sent, kept) in listOf(modern to modernTree, legacy to legacyTree)) {
      deleteAll()
      apply(sent)
      assertEquals(kept, tree())
      assertEquals(sent, content(), "and the next server gets the same")
    }
  }

  private fun writeTree(tree: Map<String, String>) = tree.forEach { (path, text) ->
    write(path, text)
  }

  private fun deleteAll() {
    state.resolve("dev-world").toFile().deleteRecursively()
  }

  @Test
  fun `what else a level has is left alone`() {
    val rest =
        mapOf(
            "dev-world/dev/data/minecraft/scoreboard.dat" to "points",
            "dev-world/dev/players/backup/a.dat" to "from last week",
            "dev-world/dev/dimensions/arena/main/region/r.0.0.mca" to "another world",
        )
    writeTree(modernTree + rest)

    assertEquals(modern, content())
    apply(mapOf("world/region/r.0.0.mca" to "a hut"), deleted = listOf("nether/region/r.0.0.mca"))

    assertEquals("a hut", content()["world/region/r.0.0.mca"])
    assertEquals(rest, tree().filterKeys { it in rest })
  }

  @Test
  fun `a world that moves on to 26 becomes a level of 26`() {
    writeTree(legacyTree)

    // Paper has converted it. The player has not been there since, and their file is as it was.
    apply(modern - "players/data/a.dat", deleted = legacy.keys.filter { !it.startsWith("players") })

    assertEquals(
        modernTree +
            mapOf(
                "dev-world/dev/players/advancements/a.json" to "{}",
                "dev-world/dev/players/stats/a.json" to "{}",
            ),
        tree(),
    )
  }

  /** The same worlds as an older Propel Dev has kept them. */
  private val splitModernTree =
      mapOf(
          "dev-world/@nether/region/r.0.0.mca" to "a portal",
          "dev-world/@players/data/a.dat" to "here",
          "dev-world/@the_end/region/r.0.0.mca" to "a city",
          "dev-world/dev/region/r.0.0.mca" to "a house",
      )

  private val splitLegacyTree =
      mapOf(
          "dev-world/@nether/DIM-1/region/r.0.0.mca" to "a portal",
          "dev-world/@nether/level.dat" to "Bukkit's",
          "dev-world/@players/advancements/a.json" to "{}",
          "dev-world/@players/data/a.dat" to "here",
          "dev-world/@players/stats/a.json" to "{}",
          "dev-world/@the_end/DIM1/region/r.0.0.mca" to "a city",
          "dev-world/dev/level.dat" to "level",
          "dev-world/dev/region/r.0.0.mca" to "a house",
      )

  @Test
  fun `one that an older Propel Dev has kept becomes a level, and nothing of it is lost`() {
    for ((split, files, kept) in
        listOf(
            Triple(
                splitModernTree,
                modern - "level.dat",
                modernTree - "dev-world/dev/level.dat",
            ),
            Triple(splitLegacyTree, legacy, legacyTree),
        )) {
      deleteAll()
      writeTree(split)
      assertEquals(files, content(), "it can be read as it is")

      store().complete("dev")

      assertEquals(kept, tree())
      assertEquals(files, content())
      store().complete("dev")
      assertEquals(kept, tree(), "once is enough")
    }
  }

  @Test
  fun `without a world there is nothing to complete`() {
    write("dev-world/@players/data/a.dat", "here")

    store().complete("dev")
    assertEquals(setOf("dev-world/@players/data/a.dat"), tree().keys)

    apply(modern - "players/data/a.dat")
    assertEquals(modernTree, tree(), "they come into the world as soon as there is one")
  }

  @Test
  fun `a conversion that was cut off is finished by whoever comes next`() {
    writeTree(splitModernTree)
    // The nether has moved, and the overworld only in part. The level.dat is still to come.
    val dimensions = state.resolve("dev-world/dev/dimensions/minecraft")
    Files.createDirectories(dimensions)
    Files.move(state.resolve("dev-world/@nether"), dimensions.resolve("the_nether"))
    write("dev-world/dev/dimensions/minecraft/overworld/data/raids.dat", "moved")
    write("dev-world/@incoming/files/level.dat", "level")
    write("dev-world/@incoming/COMMIT", marker(emptyList(), from = "SPLIT", to = "MODERN"))

    store()

    val moved = "dev-world/dev/dimensions/minecraft/overworld/data/raids.dat" to "moved"
    assertEquals(modernTree + moved, tree())
  }

  @Test
  fun `what is not the server's stays where it is`() {
    for (split in listOf(splitModernTree, splitLegacyTree)) {
      deleteAll()
      writeTree(split)
      write("dev-world/@players/.DS_Store", "a desktop's")

      store().complete("dev")

      assertEquals("here", content()["players/data/a.dat"])
      assertEquals(
          listOf("dev-world/@players/.DS_Store"),
          tree().keys.filter { it.startsWith("dev-world/@players") },
      )
    }
  }

  @Test
  fun `the players of the level that the world came from stay with it`() {
    writeTree(splitLegacyTree)
    write("dev-world/dev/playerdata/a.dat", "in the seed")
    write("dev-world/dev/playerdata/friend.dat", "in the seed")

    store().complete("dev")

    assertEquals("here", content()["players/data/a.dat"])
    assertEquals("in the seed", content()["players/data/friend.dat"])
  }

  @Test
  fun `a new world gets nothing of the one before it`() {
    writeTree(splitLegacyTree)

    store().complete("arena")
    assertEquals(legacyTree, tree(), "it goes with the world that it is from")

    val arena = scope.copy(world = "arena")
    store().apply(arena, bundle(legacy.mapValues { "arena's" }).inputStream())
    assertEquals(legacy, content())
    assertEquals(legacy.mapValues { "arena's" }, content(arena))
  }

  @Test
  fun `without any world of its own, a new one gets nothing of another either way`() {
    // A folder of somebody's is no world, whatever its name.
    write("dev-world/backup/notes.txt", "mine")
    writeTree(splitLegacyTree)
    val arena = scope.copy(world = "arena")
    store().complete("arena")
    assertEquals(legacyTree + ("dev-world/backup/notes.txt" to "mine"), tree())

    // Its plugin has unloaded the world, so only the players come.
    val player = mapOf("players/data/a.dat" to "arena's")
    store().apply(arena, bundle(player).inputStream())
    assertFalse(store().hasOverworld("arena"))
    store().complete("dev")

    assertEquals(legacy, content())
    assertEquals(player, content(arena))
    store().apply(arena, bundle(legacy).inputStream())
    assertEquals(legacy, content(arena), "also for a server up to 1.21")
  }

  @Test
  fun `a level whose overworld was deleted keeps the rest`() {
    writeTree(modernTree)
    state.resolve("dev-world/dev/dimensions/minecraft/overworld").toFile().deleteRecursively()

    store().complete("dev")

    assertFalse(store().hasOverworld("dev"))
    assertEquals(modern - "world/region/r.0.0.mca", content())
    apply(modern)
    assertTrue(store().hasOverworld("dev"))
    assertEquals(modernTree, tree())
  }

  @Test
  fun `what Bukkit had of a world goes with it`() {
    writeTree(legacyTree)
    state.resolve("dev-world/dev").toFile().deleteRecursively()

    store().complete("dev")

    assertEquals(emptyMap<String, String>(), tree())
  }

  @Test
  fun `a world that arrives without its level dat is still one of 26`() {
    writeTree(legacyTree)
    val left = legacy.keys.filter { !it.startsWith("players") }

    // The server could not make one, which it only says in its log.
    apply(modern - "level.dat", deleted = left)

    val modernFiles = modern - "level.dat"
    assertEquals(modernFiles, content().filterKeys { it in modernFiles })
    deleteAll()
    apply(modernFiles)
    assertEquals(modernTree - "dev-world/dev/level.dat", tree())
  }

  @Test
  fun `a level of Minecraft's own shares its seed and game rules with its dimensions`() {
    val shared = "dev-world/dev/data/minecraft"
    val dimensions = "dev-world/dev/dimensions/minecraft"
    val names = listOf("world_gen_settings", "game_rules", "weather", "scheduled_events")
    writeTree(
        names.associate { "$shared/$it.dat" to "the level's" } +
            mapOf(
                "dev-world/dev/level.dat" to "level",
                "$dimensions/overworld/region/r.0.0.mca" to "a house",
                "$dimensions/overworld/data/minecraft/weather.dat" to "its own",
                "$dimensions/the_nether/data/minecraft/raids.dat" to "none",
            )
    )

    store().complete("dev")

    val data = tree().filterKeys { it.startsWith(dimensions) && it.endsWith(".dat") }
    assertEquals(
        mapOf(
            "overworld/data/minecraft/game_rules.dat" to "the level's",
            "overworld/data/minecraft/scheduled_events.dat" to "the level's",
            "overworld/data/minecraft/weather.dat" to "its own",
            "overworld/data/minecraft/world_gen_settings.dat" to "the level's",
            "the_nether/data/minecraft/game_rules.dat" to "the level's",
            "the_nether/data/minecraft/raids.dat" to "none",
            "the_nether/data/minecraft/weather.dat" to "the level's",
            "the_nether/data/minecraft/world_gen_settings.dat" to "the level's",
        ),
        data.mapKeys { it.key.removePrefix("$dimensions/") },
    )
  }

  @Test
  fun `an overworld that was deleted is generated from the level's seed`() {
    writeTree(
        mapOf(
            "dev-world/dev/level.dat" to "level",
            "dev-world/dev/data/minecraft/world_gen_settings.dat" to "its seed",
            "dev-world/dev/players/data/a.dat" to "here",
        )
    )

    store().complete("dev")

    assertTrue(store().hasOverworld("dev"))
    assertEquals("its seed", content()["world/data/minecraft/world_gen_settings.dat"])
    assertEquals(emptySet<String>(), content().keys.filter { it.startsWith("nether") }.toSet())
  }

  @Test
  fun `an old map is none of 26 for a directory that only looks like it`() {
    // Up to Minecraft 1.7 the players were in `players/`, with their names.
    val old = mapOf("dev-world/dev/players/Notch.dat" to "him")
    for (layout in listOf(splitLegacyTree, splitModernTree)) {
      deleteAll()
      writeTree(layout + old)
      Files.createDirectories(state.resolve("dev-world/dev/players/data"))
      Files.createDirectories(state.resolve("dev-world/dev/dimensions/minecraft/the_end/region"))
      val before = content()
      assertTrue("world/region/r.0.0.mca" in before)

      store().complete("dev")

      assertTrue(store().hasOverworld("dev"))
      assertEquals(
          before.filterKeys { "Notch" !in it },
          content().filterKeys { "Notch" !in it },
      )
      assertEquals("him", tree()[old.keys.single()])
    }
  }

  @Test
  fun `what was kept for all worlds goes with the one that was saved last`() {
    writeTree(splitLegacyTree)
    write("dev-world/zoo/level.dat", "another")
    write("dev-world/zoo/region/r.0.0.mca", "cages")
    fun savedAt(path: String, seconds: Long) =
        Files.setLastModifiedTime(
            state.resolve("dev-world").resolve(path),
            FileTime.from(Instant.ofEpochSecond(seconds)),
        )
    for (world in listOf("dev", "zoo")) {
      tree()
          .keys
          .filter { it.startsWith("dev-world/$world/") }
          .forEach { savedAt(it.removePrefix("dev-world/"), 1_000) }
    }
    savedAt("dev/region/r.0.0.mca", 2_000)
    // Adding something to the directory itself changes its time, and saving the chunks does not.
    savedAt("zoo", 3_000)

    store().complete("arena")

    assertEquals("here", content()["players/data/a.dat"])
    assertFalse("players/data/a.dat" in content(scope.copy(world = "zoo")))
  }

  @Test
  fun `a directory that nobody may read is a problem that the session can tell`() {
    val locked = Files.createDirectories(state.resolve("dev-world/dev/lost+found"))
    val isLocked = locked.toFile().setReadable(false) && !Files.isReadable(locked)
    assumeTrue(isLocked, "this user may read everything")

    val e = assertThrows(AccessDeniedException::class.java) { store().hasWorld("dev") }

    assertEquals(locked.toRealPath().toString(), e.file)
    locked.toFile().setReadable(true)
  }

  @Test
  fun `a linked world stays linked, also one on another disk`() {
    val memory = Path.of("/dev/shm")
    val isOther =
        Files.isWritable(memory) && Files.getFileStore(memory) != Files.getFileStore(state)
    assumeTrue(isOther, "there is no other disk here")
    val disk = Files.createTempDirectory(memory, "propel-dev-test")
    try {
      Files.createDirectories(state.resolve("dev-world"))
      Files.createSymbolicLink(state.resolve("dev-world/dev"), disk)
      // Left by a move that was cut off, before an older Propel Dev wrote the source again. Many,
      // as
      // the file system decides which of the two it lists first.
      val many = (1..20).map { "stats/$it" }
      for (name in many) write("dev-world/@players/$name@moving/some/file", "a rest")
      for (name in many) write("dev-world/@players/$name/a.json", "{}")
      writeTree(splitLegacyTree)

      store().complete("dev")
      assertEquals(legacy + many.associate { "players/$it/a.json" to "{}" }, content())
      assertFalse(Files.exists(state.resolve("dev-world/@nether")))
      assertFalse(Files.exists(state.resolve("dev-world/@players")))

      val left = legacy.keys.filter { !it.startsWith("players") }
      apply(modern - "players/data/a.dat", deleted = left)
      assertEquals(modern, content().filterKeys { it in modern })
      assertTrue(Files.isSymbolicLink(state.resolve("dev-world/dev")))
      assertEquals("here", Files.readString(disk.resolve("players/data/a.dat")))
    } finally {
      disk.toFile().deleteRecursively()
    }
  }

  @Test
  fun `natively the level is the server's, and is kept as it comes`() {
    val files =
        mapOf(
            "world/level.dat" to "level",
            "world/playerdata/a.dat" to "here",
            "world/DIM-1/region/r.0.0.mca" to "a portal",
        )
    val store = DevWorldStore(state, isWholeLevel = true)

    store.apply(scope, bundle(files).inputStream())
    store.complete("dev")

    assertEquals(files, store.files(scope).mapValues { Files.readString(it.value) })
    assertEquals(files.mapKeys { it.key.replace("world/", "dev-world/dev/") }, tree())
  }
}
