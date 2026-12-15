package dev.propelmc.companion

import dev.propelmc.companion.testing.WorldsServerMock
import io.papermc.paper.connection.PlayerConfigurationConnection
import io.papermc.paper.event.player.AsyncPlayerSpawnLocationEvent
import java.io.File
import java.lang.reflect.Proxy
import org.bukkit.Location
import org.bukkit.World
import org.bukkit.WorldCreator
import org.bukkit.entity.Player
import org.bukkit.event.entity.EntityPortalEvent
import org.bukkit.event.player.PlayerPortalEvent
import org.bukkit.event.player.PlayerRespawnEvent
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.mockbukkit.mockbukkit.MockBukkit

class DevWorldRouterTest {

  @TempDir lateinit var root: File
  private lateinit var server: WorldsServerMock
  private lateinit var void: World
  private lateinit var dev: World
  private var devWorld: String? = "dev"

  @BeforeEach
  fun setUp() {
    server = MockBukkit.mock(WorldsServerMock(root))
    void = server.addDefaultWorld()
    dev = checkNotNull(server.createWorld(WorldCreator("dev")))
    dev.setSpawnLocation(10, 70, -4)
    val plugin = MockBukkit.createMockPlugin("PropelDev")
    for (listener in DevWorldRouter(server) { devWorld }.listeners()) {
      server.pluginManager.registerEvents(listener, plugin)
    }
  }

  @AfterEach fun tearDown() = MockBukkit.unmock()

  private val devSpawn
    get() = Location(dev, 10.5, 70.0, -3.5)

  /** Where a player ends up whom the server wants to put at [location]. */
  private fun joiningAt(location: Location): Location {
    val connection =
        Proxy.newProxyInstance(
            javaClass.classLoader,
            arrayOf(PlayerConfigurationConnection::class.java),
        ) { _, method, _ ->
          error("nobody asks for ${method.name}")
        } as PlayerConfigurationConnection
    val event = AsyncPlayerSpawnLocationEvent(connection, location, true)
    DevWorldRouter(server) { devWorld }
        .listeners()
        .filterIsInstance<DevWorldSpawnListener>()
        .single()
        .onSpawn(event)
    return event.spawnLocation
  }

  @Test
  fun `whoever joins for the first time appears at the dev world's spawn`() {
    assertEquals(devSpawn, joiningAt(Location(void, 0.5, 64.0, 0.5)))
  }

  @Test
  fun `whoever comes back stays where they were`() {
    val place = Location(dev, 100.0, 80.0, 100.0, 90f, 10f)
    assertEquals(place, joiningAt(place.clone()))
  }

  @Test
  fun `another world of the server's is left alone`() {
    val other = checkNotNull(server.createWorld(WorldCreator("minigame")))
    val place = Location(other, 1.0, 2.0, 3.0)
    assertEquals(place, joiningAt(place.clone()))
  }

  @Test
  fun `without a dev world the default world is the right one`() {
    val place = Location(void, 0.5, 64.0, 0.5)
    devWorld = null
    assertEquals(place, joiningAt(place.clone()), "native mode, or the snapshot's own join")
    devWorld = "gone"
    assertEquals(place, joiningAt(place.clone()), "a world that is not loaded")
    devWorld = WorldsServerMock.VOID
    assertEquals(place, joiningAt(place.clone()), "a dev world that is the default one")
  }

  @Test
  fun `an older server's event does the same`() {
    val legacy =
        DevWorldRouter(server, isPresent = { false }) { devWorld }
            .listeners()
            .filterIsInstance<LegacyDevWorldSpawnListener>()
            .single()
    @Suppress("DEPRECATION", "removal") // What these servers have instead.
    val event =
        org.spigotmc.event.player.PlayerSpawnLocationEvent(
            server.addPlayer(),
            Location(void, 0.5, 64.0, 0.5),
        )
    legacy.onSpawn(event)
    assertEquals(devSpawn, event.spawnLocation)
  }

  private fun respawn(player: Player, location: Location) =
      PlayerRespawnEvent(
          player,
          location,
          false,
          false,
          false,
          PlayerRespawnEvent.RespawnReason.DEATH,
      )

  @Test
  fun `whoever dies without a bed comes back at the dev world's spawn`() {
    val player = server.addPlayer()
    val event = respawn(player, Location(void, 0.5, 64.0, 0.5))
    server.pluginManager.callEvent(event)
    assertEquals(devSpawn, event.respawnLocation)

    val bed = Location(dev, 5.0, 65.0, 5.0)
    val inBed = respawn(player, bed)
    server.pluginManager.callEvent(inBed)
    assertEquals(bed, inBed.respawnLocation)
  }

  @Test
  fun `a portal out of the Nether leads to its place in the dev world`() {
    val nether = checkNotNull(server.createWorld(WorldCreator("_propel_void_nether")))
    val player = server.addPlayer()
    val from = Location(nether, 10.0, 60.0, 10.0)

    val back = PlayerPortalEvent(player, from, Location(void, 80.0, 60.0, 80.0))
    server.pluginManager.callEvent(back)
    assertEquals(Location(dev, 80.0, 60.0, 80.0), back.to)

    val into = PlayerPortalEvent(player, Location(dev, 80.0, 60.0, 80.0), from)
    server.pluginManager.callEvent(into)
    assertSame(nether, into.to.world)
  }

  @Test
  fun `the way out of the End leads to the dev world's spawn`() {
    val end =
        checkNotNull(
            server.createWorld(
                WorldCreator("_propel_void_the_end").environment(World.Environment.THE_END)
            )
        )
    val player = server.addPlayer()
    val from = Location(end, 0.0, 60.0, 0.0)

    val home = PlayerPortalEvent(player, from, Location(void, 0.5, 64.0, 0.5))
    server.pluginManager.callEvent(home)
    assertEquals(devSpawn, home.to)

    val item = EntityPortalEvent(player, from, Location(void, 0.5, 64.0, 0.5))
    server.pluginManager.callEvent(item)
    assertEquals(devSpawn, item.to)
  }

  @Test
  fun `what is thrown through a portal goes where a player would`() {
    val arrow = server.addPlayer()
    val event = EntityPortalEvent(arrow, arrow.location, Location(void, 80.0, 60.0, 80.0))
    server.pluginManager.callEvent(event)
    assertSame(dev, event.to?.world)

    val nowhere = EntityPortalEvent(arrow, arrow.location, null)
    server.pluginManager.callEvent(nowhere)
    assertTrue(nowhere.to == null)
  }
}
