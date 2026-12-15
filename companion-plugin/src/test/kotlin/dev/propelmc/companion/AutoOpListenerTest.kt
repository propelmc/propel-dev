package dev.propelmc.companion

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockbukkit.mockbukkit.MockBukkit
import org.mockbukkit.mockbukkit.ServerMock
import org.mockbukkit.mockbukkit.entity.PlayerMock

class AutoOpListenerTest {

  private lateinit var server: ServerMock

  @BeforeEach
  fun setUp() {
    server = MockBukkit.mock()
    val plugin = MockBukkit.createMockPlugin("PropelDev")
    server.pluginManager.registerEvents(AutoOpListener(), plugin)
  }

  @AfterEach
  fun tearDown() {
    MockBukkit.unmock()
  }

  private fun join(name: String, before: Boolean, op: Boolean = false): PlayerMock {
    val player =
        object : PlayerMock(server, name) {
          override fun hasPlayedBefore() = before
        }
    server.playerList.addOfflinePlayer(player)
    player.isOp = op
    server.addPlayer(player) // Fires the join.
    return player
  }

  @Test
  fun `whoever joins for the first time becomes an operator`() {
    assertTrue(join("Alice", before = false).isOp)
  }

  @Test
  fun `somebody who was deopped stays deopped`() {
    assertFalse(join("Bob", before = true).isOp)
  }

  @Test
  fun `somebody who has played here and is an operator stays one`() {
    assertTrue(join("Carol", before = true, op = true).isOp)
  }

  @Test
  fun `the warmup join is no operator, or every restored server would have it`() {
    assertFalse(join("PropelWarmup", before = false).isOp)
  }
}
