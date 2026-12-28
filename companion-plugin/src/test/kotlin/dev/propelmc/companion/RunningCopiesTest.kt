package dev.propelmc.companion

import dev.propelmc.companion.sync.stampOf
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** What the CLI gets from a server that goes on. */
internal class RunningCopiesTest : WorldSyncTestBase() {

  private fun copy(vararg manifest: Pair<String, String>): HostFilesDelta {
    val stamps = manifest.toMap().mapValues { stampOf(it.value.byteInputStream()) }
    sync.handlePull(HostPullDeltaRequest("c", "dev", "MyPlugin", stamps, running = true))
    assertEquals(
        emptyList<String>(),
        file(".propel-dev").list().orEmpty().filter { it.startsWith("copy") },
        "nothing of it stays behind",
    )
    return ipc.deltas.last()
  }

  /** A world needs one, or it is none. */
  private fun pushAll(vararg files: Pair<String, String>) =
      assertEquals(HostTransferStatus.OK, push("world/level.dat" to "level", *files).status)

  @Test
  fun `gives what is on the disk, and stops, saves and kicks nobody`() {
    var disabled = false
    val plugin = busy("MyPlugin") { disabled = true }
    val alice = server.addPlayer()
    pushAll("world/region/r.0.0.mca" to "old", "plugins/MyPlugin/data.yml" to "a: 1")
    loadDevWorld()
    write("dev/region/r.0.0.mca", "saved by itself")
    write("plugins/MyPlugin/data.yml", "a: 2")
    val before = server.playerSaves

    val header =
        copy(
            "world/level.dat" to "level",
            "world/region/r.0.0.mca" to "old",
            "plugins/MyPlugin/data.yml" to "a: 1",
        )

    assertEquals(HostTransferStatus.OK, header.status)
    assertEquals("saved by itself", ipc.files["world/region/r.0.0.mca"])
    assertEquals("a: 2", ipc.files["plugins/MyPlugin/data.yml"])
    assertTrue(plugin.isEnabled && !disabled && alice.isOnline)
    assertEquals(before, server.playerSaves)
  }

  @Test
  fun `what is gone is reported as gone, and what a copy has given is still saved later`() {
    pushAll("world/region/r.0.0.mca" to "old", "plugins/MyPlugin/old.yml" to "a: 1")
    loadDevWorld()
    file("plugins/MyPlugin/old.yml").delete()
    write("witness-outside/data.txt", "made by a plugin")

    copy(
        "world/level.dat" to "level",
        "world/region/r.0.0.mca" to "old",
        "plugins/MyPlugin/old.yml" to "a: 1",
    )

    assertEquals(listOf("plugins/MyPlugin/old.yml"), ipc.deleted)
    assertEquals("made by a plugin", ipc.files["server/witness-outside/data.txt"])

    write("witness-outside/data.txt", "changed since")
    pull("server/witness-outside/data.txt" to "made by a plugin")
    assertEquals("changed since", ipc.files["server/witness-outside/data.txt"])
  }

  @Test
  fun `one that cannot be made is answered, and costs nothing`() {
    sync.handlePull(HostPullDeltaRequest("c", "dev", "../evil", emptyMap(), running = true))

    assertEquals(HostTransferStatus.FAILED, ipc.deltas.last().status)
    assertEquals(HostTransferStatus.OK, pull().status)
  }
}
