package dev.propelmc.companion

import java.util.UUID
import org.bukkit.WorldCreator
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mockbukkit.mockbukkit.MockBukkit

/** [WorldSyncHandler] with what is in the server's directory beside its worlds and `plugins`. */
internal class ServerFilesTest : WorldSyncTestBase() {

  private fun pulled() = ipc.files.filterKeys { it.startsWith("server/") || it.startsWith("dim") }

  @Test
  fun `what is new in the directory since the first files came is the project's`() {
    write("bluemap/web/index.html", "a plugin's that runs in the snapshot")
    push("plugins/MyPlugin/a.yml" to "a")
    write("bluemap/web/index.html", "changed")
    write("my-data/deep/a.txt", "mine")
    write("my-file.txt", "mine too")

    pull("plugins/MyPlugin/a.yml" to "a")

    assertEquals(
        mapOf("server/my-data/deep/a.txt" to "mine", "server/my-file.txt" to "mine too"),
        pulled(),
    )
  }

  @Test
  fun `the next server gets it before the plugin runs, and gives back what has changed`() {
    val data = "server/my-data/a.txt" to "mine"

    assertEquals(HostTransferStatus.OK, push(data, "server/my-file.txt" to "x").status)

    assertEquals("mine", file("my-data/a.txt").readText())
    assertEquals("x", file("my-file.txt").readText())

    file("my-file.txt").delete()
    pull(data, "server/my-file.txt" to "x")
    assertEquals(emptyMap<String, String>(), pulled())
    assertEquals(listOf("server/my-file.txt"), ipc.deleted)
  }

  @Test
  fun `where the snapshot has something by now, that stays, and so does what the CLI has`() {
    write("shared/a.txt", "from propel.toml")

    push("server/shared/a.txt" to "an old one")

    assertEquals("from propel.toml", file("shared/a.txt").readText())
    pull("server/shared/a.txt" to "an old one")
    assertEquals(emptyMap<String, String>(), pulled())
    assertEquals(emptyList<String>(), ipc.deleted)
  }

  @Test
  fun `what every server has is no part of it, and what another kind has is left to the CLI`() {
    push("plugins/MyPlugin/a.yml" to "a")
    val servers =
        listOf("server.properties", "logs/latest.log", "ops.json", ".cache/x", "paper.jar")
    servers.forEach { write(it, "the server's") }

    pull("plugins/MyPlugin/a.yml" to "a")

    assertEquals(emptyMap<String, String>(), pulled())
    for (path in servers) {
      assertEquals(HostTransferStatus.OK, push("server/$path" to "x").status, path)
      assertEquals("the server's", file(path).readText())
      pull("server/$path" to "x")
      assertEquals(emptyList<String>(), ipc.deleted, "$path is still the CLI's")
    }
  }

  @Test
  fun `whoever changes something there that is from the snapshot is told so`() {
    write("bluemap/web/index.html", "old")
    write("quiet/a.txt", "old")
    push("plugins/MyPlugin/a.yml" to "a")
    root.walk().forEach { it.setLastModified(1_000_000) }
    unkept.deployed()
    Thread.sleep(20)
    write("bluemap/web/index.html", "new")

    assertEquals(listOf("bluemap"), pull("plugins/MyPlugin/a.yml" to "a").lostFiles)
  }

  @Test
  fun `the lists of players go along, and the running server reads them again`() {
    write("whitelist.json", "[]")
    write("usercache.json", "[]")
    val bob = UUID(0, 2)
    val users =
        """[{"name":"Bob","uuid":"$bob","expiresOn":"x"},{"name":"Alice","uuid":"$alice"}]"""

    push("server/whitelist.json" to "[1]", "server/usercache.json" to users)

    assertEquals("[1]", file("whitelist.json").readText())
    assertEquals(listOf("whitelist", "bans", "ipBans"), server.minecraft.read)
    assertEquals(listOf("Alice", "Bob"), server.minecraft.known.values.toList(), "Bob came last")

    server.minecraft.onSaveNames = { write("usercache.json", "[]") }
    pull("server/whitelist.json" to "[1]", "server/usercache.json" to users)
    assertEquals(mapOf("server/usercache.json" to "[]"), pulled(), "written at the last moment")
  }

  @Test
  fun `lists that are none do not keep the plugin from being tried`() {
    assertEquals(HostTransferStatus.OK, push("server/usercache.json" to "{").status)
    assertEquals(HostTransferStatus.OK, push("server/usercache.json" to "[{}]").status)
  }

  // ── The worlds of plugins ───────────────────────────────────────────

  @Test
  fun `a world that the plugin has made is saved and kept, up to 1_21 in the directory`() {
    push("plugins/MyPlugin/a.yml" to "a")
    loadDevWorld()
    server.createWorld(WorldCreator("arena"))
    write("arena/region/r.0.0.mca", "arena")

    pull("plugins/MyPlugin/a.yml" to "a")

    assertEquals(mapOf("server/arena/region/r.0.0.mca" to "arena"), pulled())
    assertTrue("arena" in server.saved, "${server.saved}")
  }

  @Test
  fun `and from 26 on in the level`() {
    start(modern = true)
    server.addOtherDimensions()
    push("plugins/MyPlugin/a.yml" to "a", "dimensions/minecraft/old/region/r.mca" to "old")
    loadDevWorld()
    server.createWorld(WorldCreator("arena"))
    val worlds = file("_propel_void/dimensions/minecraft")
    write("${worlds.relativeTo(root)}/arena/region/r.0.0.mca", "arena")
    assertEquals("old", worlds.resolve("old/region/r.mca").readText())

    pull("plugins/MyPlugin/a.yml" to "a", "dimensions/minecraft/old/region/r.mca" to "old")

    assertEquals(mapOf("dimensions/minecraft/arena/region/r.0.0.mca" to "arena"), pulled())
    assertTrue("arena" in server.saved, "${server.saved}")
    assertFalse("_propel_void" in server.saved)
  }

  @Test
  fun `one by the name of the world that is played in now stays with the CLI`() {
    for (modern in listOf(false, true)) {
      start(modern)
      val root = if (modern) "dimensions/minecraft/dev" else "server/dev"

      assertEquals(HostTransferStatus.OK, push("$root/region/r.mca" to "arena").status)

      assertFalse(file(".").walk().any { it.name == "r.mca" }, "modern: $modern")
      loadDevWorld()
      pull("$root/region/r.mca" to "arena")
      assertEquals(emptyMap<String, String>(), pulled())
      assertEquals(emptyList<String>(), ipc.deleted)
    }
  }

  @Test
  fun `worlds of 26 stay with the CLI while an older server runs`() {
    val world = "dimensions/minecraft/arena/region/r.mca" to "arena"

    assertEquals(HostTransferStatus.OK, push(world).status)

    pull(world)
    assertEquals(emptyList<String>(), ipc.deleted)
  }

  @Test
  fun `a world that the snapshot has loaded is not replaced`() {
    start(modern = true)
    server.createWorld(WorldCreator("lobby"))
    val file = file("_propel_void/dimensions/minecraft/lobby/a.mca").apply { writeText("lobby") }

    push("dimensions/minecraft/lobby/a.mca" to "x")

    assertEquals("lobby", file.readText())
    assertTrue(MockBukkit.isMocked())
  }
}
