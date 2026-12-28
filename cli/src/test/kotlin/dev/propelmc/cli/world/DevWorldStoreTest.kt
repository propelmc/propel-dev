package dev.propelmc.cli.world

import com.google.gson.Gson
import dev.propelmc.cli.sync.UnsafePathException
import dev.propelmc.cli.sync.stampOf
import java.io.IOException
import java.nio.file.Files
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.Test

class DevWorldStoreTest : DevWorldStoreTestBase() {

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
  fun `a world of a plugin goes into the level, and what else the server had beside it`() {
    write("dev-world/dev/level.dat", "level")
    write("dev-world/dev/dimensions/minecraft/overworld/region/a.mca", "blocks")

    apply(
        mapOf(
            "world/region/a.mca" to "new blocks",
            "dimensions/minecraft/arena/region/a.mca" to "arena",
            "server/bluemap/index.html" to "map",
            "server/whitelist.json" to "[]",
        )
    )

    assertEquals(
        mapOf(
            "dev-world/@server/bluemap/index.html" to "map",
            "dev-world/@server/whitelist.json" to "[]",
            "dev-world/dev/dimensions/minecraft/arena/region/a.mca" to "arena",
            "dev-world/dev/dimensions/minecraft/overworld/region/a.mca" to "new blocks",
            "dev-world/dev/level.dat" to "level",
        ),
        tree(),
    )
    assertEquals(
        listOf(
            "dimensions/minecraft/arena/region/a.mca",
            "level.dat",
            "server/bluemap/index.html",
            "server/whitelist.json",
            "world/region/a.mca",
        ),
        store().files(scope).keys.toList(),
        "each only once",
    )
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
