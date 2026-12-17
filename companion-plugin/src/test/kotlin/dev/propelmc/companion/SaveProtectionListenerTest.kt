package dev.propelmc.companion

import dev.propelmc.companion.CompanionSocketServer.StatusUpdate
import dev.propelmc.companion.host.HostLoadReport
import dev.propelmc.companion.host.HostPluginsInstalled
import dev.propelmc.companion.testing.WorldsServerMock
import java.io.File
import org.bukkit.Material
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.mockbukkit.mockbukkit.MockBukkit
import org.mockbukkit.mockbukkit.entity.PlayerMock
import org.mockbukkit.mockbukkit.simulate.entity.PlayerSimulation

class SaveProtectionListenerTest {

  @TempDir lateinit var root: File
  private lateinit var server: WorldsServerMock
  private lateinit var handler: CompanionMessageHandler
  private lateinit var player: PlayerMock

  @BeforeEach
  fun setUp() {
    server = MockBukkit.mock(WorldsServerMock(root))
    server.addDefaultWorld()
    val plugin = MockBukkit.createMockPlugin("PropelDev")
    handler = CompanionMessageHandler(plugin, { error("no load here") }, SilentIpc, File("."))
    server.pluginManager.registerEvents(SaveProtectionListener(handler), plugin)
    player = server.addPlayer()
  }

  @AfterEach
  fun tearDown() {
    MockBukkit.unmock()
  }

  private fun breakAndPlaceAreCancelled(): List<Boolean> {
    val block = player.world.getBlockAt(0, 1, 0).apply { type = Material.STONE }
    val simulation = PlayerSimulation(player)
    val broken = checkNotNull(simulation.simulateBlockBreak(block))
    val placed = checkNotNull(simulation.simulateBlockPlace(Material.DIRT, player.location))
    return listOf(broken.isCancelled, placed.isCancelled)
  }

  @Test
  fun `blocks can be edited while nothing is rebuilding`() {
    assertFalse(breakAndPlaceAreCancelled().any { it })
  }

  @Test
  fun `edits are allowed while building and cancelled while saving until ready`() {
    handler.handleStatus(StatusUpdate("building", null, null))
    assertFalse(breakAndPlaceAreCancelled().any { it })

    handler.handleStatus(StatusUpdate("saving", null, null))
    assertTrue(breakAndPlaceAreCancelled().all { it })

    handler.handleStatus(StatusUpdate("ready", null, null))
    assertFalse(breakAndPlaceAreCancelled().any { it })
  }

  private object SilentIpc : CompanionIpc {
    override fun sendReport(report: HostLoadReport) = Unit

    override fun sendInstantReport(report: HostInstantSwapReport) = Unit

    override fun sendSaveComplete() = Unit

    override fun sendLoadProgress(requestId: String, stage: String) = Unit

    override fun sendWorldReport(report: HostWorldReport) = Unit

    override fun sendFilesPushed(report: HostFilesPushed) = Unit

    override fun sendPluginsInstalled(report: HostPluginsInstalled) = Unit

    override fun sendFilesDelta(header: HostFilesDelta, bundle: java.io.File?) = Unit
  }
}
