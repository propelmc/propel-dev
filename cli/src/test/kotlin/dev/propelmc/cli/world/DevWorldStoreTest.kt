package dev.propelmc.cli.world

import com.google.gson.Gson
import dev.propelmc.cli.sync.BundleWriter
import dev.propelmc.cli.sync.UnsafePathException
import dev.propelmc.cli.sync.stampOf
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class DevWorldStoreTest {

  @TempDir lateinit var state: Path
  private val scope = SyncScope("dev", "Shop")
  private val windows = System.getProperty("os.name").startsWith("Windows")

  private fun store() = DevWorldStore(state)

  private fun write(path: String, text: String) {
    val file = state.resolve(path)
    Files.createDirectories(file.parent)
    Files.writeString(file, text)
  }

  /** Every file of the state directory, with its content. */
  private fun tree(): Map<String, String> =
      Files.walk(state).use { paths ->
        paths
            .filter(Files::isRegularFile)
            .toList()
            .associate { state.relativize(it).joinToString("/") to Files.readString(it) }
            .toSortedMap()
      }

  private fun bundle(files: Map<String, String>, deleted: List<String> = emptyList()): ByteArray {
    val out = ByteArrayOutputStream()
    val writer = BundleWriter(out)
    files.forEach { (path, text) -> writer.file(path, text.byteInputStream()) }
    deleted.forEach(writer::deleted)
    writer.finish()
    return out.toByteArray()
  }

  private fun apply(files: Map<String, String>, deleted: List<String> = emptyList()) =
      store().apply(scope, bundle(files, deleted).inputStream())

  private fun aState() {
    write("dev-world/dev/level.dat", "level")
    write("dev-world/dev/region/r.0.0.mca", "blocks")
    write("dev-world/dev/playerdata/a.dat", "here")
    write("dev-world/@plugins/Shop/config.yml", "a: 1")
    write("ops.json", "[]")
  }

  // ── Reading ─────────────────────────────────────────────────────────

  @Test
  fun `names every file of a world and nothing of another`() {
    aState()
    write("dev-world/other/level.dat", "x")
    write("dev-world/@plugins/Else/config.yml", "x")
    write("dev-world/dev/session.lock", "x")
    write("seed-world.sha256", "x")

    val files = store().files(scope)

    assertEquals(
        listOf(
            "ops.json",
            "players/data/a.dat",
            "plugins/Shop/config.yml",
            "world/level.dat",
            "world/region/r.0.0.mca",
        ),
        files.keys.toList(),
    )
    assertEquals("blocks", Files.readString(files["world/region/r.0.0.mca"]))
  }

  @Test
  fun `a project without state has none`() {
    assertTrue(store().files(scope).isEmpty())
    assertTrue(tree().isEmpty(), "reading creates nothing")
  }

  @Test
  fun `the manifest has a stamp for each file`() {
    write("dev-world/dev/level.dat", "level")

    val stamp = stampOf("level".byteInputStream())
    assertEquals(mapOf("world/level.dat" to stamp), store().manifest(scope))
  }

  @Test
  fun `a world that is linked is read, and a link in it refused`() {
    assumeFalse(windows)
    write("elsewhere/level.dat", "level")
    Files.createDirectories(state.resolve("dev-world"))
    val world = state.resolve("dev-world/dev")
    Files.createSymbolicLink(world, state.resolve("elsewhere"))
    assertEquals(setOf("world/level.dat"), store().files(scope).keys)

    Files.createSymbolicLink(world.resolve("link"), state.resolve("ops.json"))
    val e = assertThrows(WorldException::class.java) { store().files(scope) }
    assertTrue(e.message!!.contains("neither a file nor a directory"), e.message)
  }

  @Test
  fun `a name that only works here is refused`() {
    assumeFalse(windows)
    write("dev-world/dev/a:b", "x")

    val e = assertThrows(WorldException::class.java) { store().files(scope) }
    assertTrue(e.message!!.contains("does not work on every system"), e.message)
  }

  // ── Applying ────────────────────────────────────────────────────────

  @Test
  fun `puts a delta where each file belongs`() {
    aState()

    val applied =
        apply(
            mapOf(
                "world/level.dat" to "new level",
                "world/region/r.1.0.mca" to "new",
                "players/stats/a.json" to "{}",
                "plugins/Shop/data/shop.db" to "rows",
                "ops.json" to "[1]",
            ),
            deleted = listOf("world/region/r.0.0.mca", "players/data/a.dat"),
        )

    assertEquals(AppliedDelta(changed = 5, deleted = 2, bytes = 21), applied)
    assertEquals(
        mapOf(
            "dev-world/@plugins/Shop/config.yml" to "a: 1",
            "dev-world/@plugins/Shop/data/shop.db" to "rows",
            "dev-world/dev/level.dat" to "new level",
            "dev-world/dev/region/r.1.0.mca" to "new",
            "dev-world/dev/stats/a.json" to "{}",
            "ops.json" to "[1]",
        ),
        tree(),
    )
    assertFalse(Files.exists(state.resolve("dev-world/dev/playerdata")), "it is empty now")
  }

  @Test
  fun `an empty delta changes nothing`() {
    aState()
    val before = tree()

    assertEquals(AppliedDelta(0, 0, 0), apply(emptyMap()))

    assertEquals(before, tree())
  }

  @Test
  fun `a file may take a directory's place, and the other way round`() {
    write("dev-world/@plugins/Shop/data", "a file")
    write("dev-world/@plugins/Shop/cache/a", "a directory")

    apply(
        mapOf("plugins/Shop/data/new" to "a directory", "plugins/Shop/cache" to "a file"),
        deleted = listOf("plugins/Shop/data", "plugins/Shop/cache/a", "plugins/Shop/never/was"),
    )

    assertEquals(
        mapOf(
            "dev-world/@plugins/Shop/cache" to "a file",
            "dev-world/@plugins/Shop/data/new" to "a directory",
        ),
        tree(),
    )
  }

  @Test
  fun `a file replaces a directory that only this side still has files in`() {
    write("dev-world/@plugins/Shop/cache/ignored", "x")

    apply(mapOf("plugins/Shop/cache" to "a file"))

    assertEquals(mapOf("dev-world/@plugins/Shop/cache" to "a file"), tree())
  }

  // ── The level ───────────────────────────────────────────────────────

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
  fun `a linked world stays linked, also one on another disk`() {
    val memory = Path.of("/dev/shm")
    val isOther =
        Files.isWritable(memory) && Files.getFileStore(memory) != Files.getFileStore(state)
    assumeTrue(isOther, "there is no other disk here")
    val disk = Files.createTempDirectory(memory, "propel-dev-test")
    try {
      Files.createDirectories(state.resolve("dev-world"))
      Files.createSymbolicLink(state.resolve("dev-world/dev"), disk)
      writeTree(splitLegacyTree)
      // Left by a move that was cut off while the source went, which is whole in its new place.
      write("dev-world/@nether/DIM-1@moving/region/r.0.0.mca", "a portal")

      store().complete("dev")
      assertEquals(legacy, content())
      assertFalse(Files.exists(state.resolve("dev-world/@nether")))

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

  // ── The plugins it builds on ────────────────────────────────────────

  private val withVault = SyncScope("dev", "Shop", listOf("Vault"))

  @Test
  fun `the data of the plugins it builds on is kept beside its own`() {
    aState()
    val files = mapOf("plugins/Vault/money.yml" to "rich")

    store().apply(withVault, bundle(files).inputStream())

    assertEquals("rich", tree()["dev-world/@plugins/Vault/money.yml"])
    assertTrue("plugins/Vault/money.yml" in store().files(withVault))
    assertFalse("plugins/Vault/money.yml" in store().files(scope), "nobody asked for it")
    assertEquals(setOf("Shop", "Vault"), store().pluginsWithData())
  }

  @Test
  fun `only the plugins that are named lose their data`() {
    aState()
    write("dev-world/@plugins/Vault/money.yml", "rich")
    write("dev-world/@plugins/Perms/groups.yml", "admin")
    val before = tree()

    assertEquals(setOf("Vault"), store().forget(listOf("Vault", "Never")))

    assertEquals(before - "dev-world/@plugins/Vault/money.yml", tree())
    assertEquals(setOf("Perms", "Shop"), store().pluginsWithData())
    assertEquals(emptySet<String>(), store().forget(listOf("Vault")))
  }

  @Test
  fun `a project without state has no plugin's data to lose`() {
    assertEquals(emptySet<String>(), store().pluginsWithData())
    assertEquals(emptySet<String>(), store().forget(listOf("Vault")))
    assertTrue(tree().isEmpty())
  }

  @Test
  fun `a complete delta with their data is finished as well`() {
    write("dev-world/@plugins/Vault/old.yml", "x")
    write("dev-world/@incoming/files/plugins/Vault/money.yml", "rich")
    val commit =
        mapOf(
            "world" to "dev",
            "plugin" to "Shop",
            "dependencies" to listOf("Vault"),
            "deleted" to listOf("plugins/Vault/old.yml"),
        )
    write("dev-world/@incoming/COMMIT", Gson().toJson(commit))

    store()

    assertEquals(mapOf("dev-world/@plugins/Vault/money.yml" to "rich"), tree())
  }

  // ── Refusals ────────────────────────────────────────────────────────

  @Test
  fun `a file that is not part of the state fails the whole delta`() {
    aState()
    val before = tree()

    for (path in
        listOf(
            "build/a.jar",
            "plugins/Else/x",
            "plugins/Shop",
            "seed-world.sha256",
            "ops.json/x",
            "level.dat/x",
            "world",
        )) {
      for ((files, deleted) in
          listOf(
              mapOf("world/new" to "x", path to "x") to emptyList(),
              emptyMap<String, String>() to listOf(path),
          )) {
        val e = assertThrows(WorldException::class.java) { apply(files, deleted) }
        assertEquals("the server sent \"$path\", which is not part of the dev world", e.message)
      }
      store()
      assertEquals(before, tree())
    }
  }

  @Test
  fun `never writes or deletes through a link`() {
    assumeFalse(windows)
    write("secret/file", "secret")
    Files.createDirectories(state.resolve("dev-world/dev"))
    Files.createSymbolicLink(state.resolve("dev-world/dev/data"), state.resolve("secret"))

    for ((files, deleted) in
        listOf(
            mapOf("world/data/file" to "x") to emptyList(),
            emptyMap<String, String>() to listOf("world/data/file"),
        )) {
      assertThrows(UnsafePathException::class.java) { apply(files, deleted) }
    }
    assertEquals("secret", Files.readString(state.resolve("secret/file")))
  }

  @Test
  fun `a bundle cut short leaves everything as it was`() {
    aState()
    val before = tree()
    val whole = bundle(mapOf("world/level.dat" to "x".repeat(500), "ops.json" to "[1]"))

    assertThrows(IOException::class.java) {
      store().apply(scope, whole.copyOf(whole.size - 12).inputStream())
    }

    store()
    assertEquals(before, tree())
  }

  // ── Killed in between ───────────────────────────────────────────────

  private fun marker(deleted: List<String>, from: String = "LEGACY", to: String = from) =
      Gson()
          .toJson(
              mapOf(
                  "world" to "dev",
                  "plugin" to "Shop",
                  "deleted" to deleted,
                  "from" to from,
                  "to" to to,
              )
          )

  @Test
  fun `a delta that was complete is finished by whoever comes next`() {
    aState()
    // One of two files has already been moved, and the deletion done, when the process died.
    write("dev-world/dev/region/r.0.0.mca", "moved")
    write("dev-world/@incoming/files/players/data/a.dat", "there")
    write("dev-world/@incoming/COMMIT", marker(listOf("world/data/raids.dat")))

    store()

    assertEquals(
        mapOf(
            "dev-world/@plugins/Shop/config.yml" to "a: 1",
            "dev-world/dev/level.dat" to "level",
            "dev-world/dev/playerdata/a.dat" to "there",
            "dev-world/dev/region/r.0.0.mca" to "moved",
            "ops.json" to "[]",
        ),
        tree(),
    )
  }

  @Test
  fun `a delta that was not complete is dropped`() {
    aState()
    val before = tree()

    for (marker in listOf("COMMIT.tmp" to marker(listOf("world/level.dat")), "COMMIT" to "{no")) {
      write("dev-world/@incoming/files/world/level.dat", "half")
      write("dev-world/@incoming/${marker.first}", marker.second)

      store()

      assertEquals(before, tree())
    }
  }

  @Test
  fun `a pending commit left on an already-open store is finished before files, manifest or apply`() {
    aState()
    val openStore = store()
    // Simulate a previous apply() that wrote COMMIT and died mid-move.
    write("dev-world/@incoming/files/world/region/r.0.0.mca", "committed")
    write("dev-world/@incoming/COMMIT", marker(emptyList()))

    // Reading via files() on the already-open store must finish the commit first.
    val files = openStore.files(scope)
    assertEquals("committed", Files.readString(files.getValue("world/region/r.0.0.mca")))
    assertFalse(Files.exists(state.resolve("dev-world/@incoming")))

    // And apply() on an already-open store with a pending commit must finish it, never wipe it.
    write("dev-world/@incoming/files/players/data/a.dat", "saved-player")
    write("dev-world/@incoming/COMMIT", marker(emptyList()))
    openStore.apply(scope, bundle(mapOf("ops.json" to "[2]")).inputStream())
    assertEquals("saved-player", Files.readString(state.resolve("dev-world/dev/playerdata/a.dat")))
    assertEquals("[2]", Files.readString(state.resolve("ops.json")))
  }
}
