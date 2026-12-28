package dev.propelmc.companion

import org.bukkit.Material
import org.bukkit.Statistic
import org.bukkit.entity.Boat
import org.bukkit.inventory.ItemStack
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mockbukkit.mockbukkit.entity.PlayerMock

/** [ServerStop] as part of a save. What a real server makes of it, `compare/` finds out. */
internal class ServerStopTest : WorldSyncTestBase() {

  @Test
  fun `a plugin that asks is told that the server stops, as long as it is being disabled`() {
    val told = mutableListOf<Boolean>()
    busy("MyPlugin") { told += server.isStopping }

    pull()

    assertEquals(listOf(true), told)
    assertFalse(server.isStopping, "this one may go on, if no other comes")
  }

  @Test
  fun `that ends also when a plugin fails to stop`() {
    busy("MyPlugin") { error("made to") }

    pull()

    assertFalse(server.isStopping)
  }

  @Test
  fun `players close what they have open before they are saved`() {
    val player = server.addPlayer()
    player.openInventory(server.createInventory(null, 9))
    player.setItemOnCursor(ItemStack(Material.DIAMOND, 5))
    var isOpenAtTheSave = true
    server.onSavePlayers = { isOpenAtTheSave = !player.itemOnCursor.isEmpty }

    pull()

    assertFalse(isOpenAtTheSave)
    assertEquals(1, player.getStatistic(Statistic.LEAVE_GAME))
  }

  @Test
  fun `of those who share a vehicle, the last one is saved with it`() {
    val saved = mutableListOf<Pair<String, Int>>()
    val boat = server.addSimpleWorld("sea").spawn(server.worlds[0].spawnLocation, Boat::class.java)
    val riders =
        listOf("Alice", "Bob").map { name ->
          object : PlayerMock(server, name) {
            override fun saveData() {
              saved += name to boat.passengers.size
            }
          }
        }
    riders.forEach(server::addPlayer)
    riders.forEach { boat.addPassenger(it) }

    pull()

    assertEquals(listOf("Bob" to 1), saved)
    assertEquals(boat.location, riders[0].location, "where Alice sat")
  }

  @Test
  fun `whoever stays for a second save has left only once`() {
    val player = server.addPlayer()

    repeat(2) { pull() }

    assertEquals(1, player.getStatistic(Statistic.LEAVE_GAME))
  }

  @Test
  fun `one player who cannot be helped does not keep the world from being saved`() {
    server.addPlayer(
        object : PlayerMock(server, "Odd") {
          override fun isSleeping() = error("made to")
        }
    )
    val other = server.addPlayer()

    assertEquals(HostTransferStatus.OK, pull().status)
    assertEquals(1, other.getStatistic(Statistic.LEAVE_GAME))
    assertTrue(server.playerSaves > 0)
  }
}
