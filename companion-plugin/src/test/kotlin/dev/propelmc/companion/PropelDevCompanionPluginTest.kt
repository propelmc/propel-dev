package dev.propelmc.companion

import dev.propelmc.companion.testing.FakeMetadataService
import dev.propelmc.companion.testing.WorldsServerMock
import dev.propelmc.companion.testing.listAsWaiting
import java.io.BufferedReader
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import org.bukkit.event.player.AsyncPlayerPreLoginEvent
import org.bukkit.event.server.ServerLoadEvent
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import org.mockbukkit.mockbukkit.MockBukkit
import org.spigotmc.WatchdogThread

/** The companion as Paper runs it: its own `plugin.yml`, command, listeners and socket. */
class PropelDevCompanionPluginTest {

  @TempDir lateinit var root: File
  private lateinit var server: WorldsServerMock
  private lateinit var plugin: PropelDevCompanionPlugin
  private lateinit var metadata: FakeMetadataService

  @BeforeEach
  fun setUp() {
    for (port in listOf(CompanionSocketServer.DEFAULT_PORT, MDS_PORT)) {
      val free = runCatching { ServerSocket(port).close() }.isSuccess
      assumeTrue(free, "port $port is in use on this host")
    }
    metadata = FakeMetadataService(MDS_PORT)
    server = MockBukkit.mock(WorldsServerMock(root))
    server.addDefaultWorld()
    plugin = MockBukkit.load(PropelDevCompanionPlugin::class.java)
  }

  @AfterEach
  fun tearDown() {
    if (MockBukkit.isMocked()) MockBukkit.unmock()
    if (::metadata.isInitialized) metadata.close()
  }

  private fun handshake(token: String): String? = connected(token) { welcome, _ -> welcome }

  private fun <T> connected(token: String, block: (String?, Socket) -> T): T =
      Socket("127.0.0.1", CompanionSocketServer.DEFAULT_PORT).use { socket ->
        socket.soTimeout = 5_000
        val version = CompanionSocketServer.PROTOCOL_VERSION
        socket.send("""{"type":"hello","token":"$token","protocolVersion":$version}""")
        block(socket.inputStream.bufferedReader().readLine(), socket)
      }

  private fun Socket.send(line: String) = outputStream.write("$line\n".toByteArray())

  private fun login(name: String): AsyncPlayerPreLoginEvent {
    @Suppress("DEPRECATION") // The others want a connection, too.
    val event = AsyncPlayerPreLoginEvent(name, InetAddress.getLoopbackAddress(), UUID.randomUUID())
    // On this thread, as Paper does it for an asynchronous event.
    for (listener in event.handlers.registeredListeners) listener.callEvent(event)
    return event
  }

  @Test
  fun `plugin yml names the companion`() {
    assertEquals("PropelDev", plugin.name)
    assertTrue(plugin.isEnabled)
  }

  @Test
  fun `nobody gets in before the session token is known`() {
    assertNull(handshake(""))
    assertNull(handshake("secret"))

    metadata.publish(version = 1, token = "secret")

    assertTrue(handshake("secret")!!.contains("\"welcome\""))
    assertNull(handshake("another"))
  }

  @Test
  fun `a reset's new token replaces the old one`() {
    metadata.publish(version = 1, token = "first")
    assertNotNull(handshake("first"))

    metadata.publish(version = 2, token = "second")

    assertNull(handshake("first"))
    assertNotNull(handshake("second"))
  }

  @Test
  fun `players wait for the deploy that the metadata announces`() {
    metadata.publish(version = 1, pending = true)
    val logins = listOf("Player0", "Player1")
    val events = ConcurrentHashMap<String, AsyncPlayerPreLoginEvent>()
    val threads = logins.map { name -> thread { events[name] = login(name) } }
    Thread.sleep(100)
    assertTrue(events.isEmpty(), "nobody may join before the plugin runs")

    connected("secret") { _, socket ->
      socket.send("""{"type":"deployComplete"}""")
      tickUntil { threads.none { it.isAlive } }
    }

    assertEquals(
        listOf(AsyncPlayerPreLoginEvent.Result.ALLOWED, AsyncPlayerPreLoginEvent.Result.ALLOWED),
        events.values.map { it.loginResult },
    )
  }

  @Test
  fun `a failed deploy turns them away`() {
    metadata.publish(version = 1, pending = true)
    connected("secret") { _, socket ->
      val event = AtomicReference<AsyncPlayerPreLoginEvent>()
      val login = thread { event.set(login("Player")) }
      socket.send("""{"type":"deployFailed"}""")
      tickUntil { !login.isAlive }

      assertEquals(AsyncPlayerPreLoginEvent.Result.KICK_OTHER, event.get().loginResult)
    }
  }

  @Test
  fun `takes files and gives them back over its socket`() {
    metadata.publish(version = 1)
    connected("secret") { _, socket ->
      val reader = socket.inputStream.bufferedReader(Charsets.ISO_8859_1)
      socket.send("""{"type":"pushFiles","requestId":"p1","worldName":"w","pluginName":"P"}""")
      socket.send("""{"type":"chunk","requestId":"p1","abort":true}""")
      val pushed = lineWhileTicking(reader)
      assertTrue(pushed.contains("\"filesPushed\"") && pushed.contains("broke off"), pushed)

      socket.send("""{"type":"pullDelta","requestId":"d1","worldName":"w","pluginName":"P"}""")
      val delta = lineWhileTicking(reader)
      assertTrue(delta.contains("\"filesDelta\"") && delta.contains("\"status\":\"ok\""), delta)
      assertEquals(1, server.playerSaves)
    }
  }

  @Test
  fun `the answer to a load names the others that do not run`() {
    metadata.publish(version = 1)
    MockBukkit.createMockPlugin("Runs")
    for (name in listOf("Shop", "Other")) {
      server.pluginManager.disablePlugin(MockBukkit.createMockPlugin(name))
    }
    val answer = answerToLoad()
    assertTrue(answer.contains("\"notRunning\":[{\"name\":\"Other\"}]"), answer)
  }

  @Test
  fun `and those with data that nobody keeps`() {
    metadata.publish(version = 1)
    for (name in listOf("Shop", "Bank", "Maps", "Empty", "None")) {
      MockBukkit.createMockPlugin(name)
      val data = File(server.pluginsFolder, name)
      if (name != "None") data.mkdirs()
      if (name != "Empty" && name != "None") File(data, "config.yml").writeText("a: 1")
    }
    File(server.pluginsFolder, "Gone").mkdirs()
    val answer = answerToLoad()
    assertTrue(answer.contains("\"unkept\":[\"Bank\",\"Maps\"]"), answer)
  }

  @Test
  @EnabledOnOs(OS.LINUX)
  fun `and the ports that only the server itself gets to`() {
    metadata.publish(version = 1)
    MockBukkit.createMockPlugin("Shop")
    ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { web ->
      val answer = answerToLoad()
      val ports = answer.substringAfter("\"loopbackPorts\":[").substringBefore("]").split(",")
      assertTrue("${web.localPort}" in ports, answer)
    }
  }

  private fun answerToLoad(): String {
    lateinit var answer: String
    connected("secret") { _, socket ->
      val reader = socket.inputStream.bufferedReader()
      socket.send("""{"type":"load","requestId":"l1","pluginName":"Shop"}""")
      assertTrue(lineWhileTicking(reader).contains("\"loadProgress\""))
      answer = lineWhileTicking(reader)
    }
    return answer
  }

  @Test
  fun `the server's watchdog looks away from what the companion is asked for`() {
    metadata.publish(version = 1)
    WatchdogThread.ticks.clear()
    WatchdogThread.hasStarted = true
    try {
      connected("secret") { _, socket ->
        socket.send("""{"type":"load","requestId":"l1","pluginName":"Shop"}""")
        lineWhileTicking(socket.inputStream.bufferedReader())
        assertEquals(listOf(true, false), WatchdogThread.ticks)
      }
    } finally {
      WatchdogThread.hasStarted = false
    }
  }

  private fun lineWhileTicking(reader: BufferedReader): String {
    tickUntil { reader.ready() }
    return reader.readLine()
  }

  private fun tickUntil(condition: () -> Boolean) {
    val deadline = System.currentTimeMillis() + 5_000
    while (!condition()) {
      check(System.currentTimeMillis() < deadline) { "timed out" }
      server.scheduler.performOneTick()
      Thread.sleep(5)
    }
  }

  @Test
  fun `readiness follows ServerLoadEvent`() {
    metadata.publish(version = 1)
    assertTrue(handshake("secret")!!.contains("\"serverReady\":false"))
    server.pluginManager.callEvent(ServerLoadEvent(ServerLoadEvent.LoadType.STARTUP))
    assertTrue(handshake("secret")!!.contains("\"serverReady\":true"))
  }

  @Test
  fun `the warmup player leaves once the server has its legacy materials`() {
    val mayFinish = CountDownLatch(1)
    val asked = CountDownLatch(1)
    var isDone = false
    server.onLegacyMaterial = {
      asked.countDown()
      mayFinish.await()
      Thread.sleep(50)
      isDone = true
    }
    server.pluginManager.callEvent(ServerLoadEvent(ServerLoadEvent.LoadType.STARTUP))
    assertTrue(asked.await(5, TimeUnit.SECONDS), "nobody asked for one")

    server.addPlayer("Steve").disconnect()
    assertFalse(isDone, "somebody else doesn't wait")

    val warmup = server.addPlayer(DeployLoginLatch.WARMUP_PLAYER)
    mayFinish.countDown()
    warmup.disconnect()
    assertTrue(isDone, "the snapshot would be taken without them")
  }

  @Test
  fun `a server that has its plugins leaves the legacy materials to them`() {
    val askedBy = CopyOnWriteArrayList<Thread>()
    server.onLegacyMaterial = { askedBy += Thread.currentThread() }
    MockBukkit.createMockPlugin("Trains")

    server.pluginManager.callEvent(ServerLoadEvent(ServerLoadEvent.LoadType.STARTUP))
    server.addPlayer(DeployLoginLatch.WARMUP_PLAYER).disconnect()

    assertEquals(emptyList<Thread>(), askedBy)
  }

  @Test
  fun `the CLI hears whose data it keeps`() {
    metadata.publish(version = 1)
    val directory =
        File(plugin.dataFolder.absoluteFile.parentFile.parentFile, ".propel-dev/waiting")
    listAsWaiting(directory, "Trains")

    server.pluginManager.callEvent(ServerLoadEvent(ServerLoadEvent.LoadType.STARTUP))

    assertTrue(handshake("secret")!!.contains("\"dependencies\":[\"Trains\"]"))
    directory.deleteRecursively()
  }

  @Test
  fun `warmup-world runs the warmup and prints the line the recipe waits for`() {
    val console = server.consoleSender
    assertTrue(server.dispatchCommand(console, "propeldev warmup-world"))
    val line = console.nextMessage()!!
    assertTrue(line.startsWith(PropelDevCompanionPlugin.WARMUP_DONE), line)
    assertNull(server.getWorld(WorldRefresher.WARMUP_WORLD_NAME), "the world must be gone again")
  }

  @Test
  fun `a warmup that fails says why, and not the line the recipe waits for`() {
    server.refusesWorlds = true
    val console = server.consoleSender
    assertTrue(server.dispatchCommand(console, "propeldev warmup-world"))
    assertEquals(
        "World warmup failed: the server refused to load the warmup world",
        console.nextMessage(),
    )
  }

  @Test
  fun `an unknown subcommand prints the usage`() {
    val console = server.consoleSender
    server.dispatchCommand(console, "propeldev nonsense")
    assertEquals("/propeldev warmup-world", console.nextMessage())
  }

  @Test
  fun `the subcommand completes`() {
    val command = checkNotNull(plugin.getCommand("propeldev"))
    val console = server.consoleSender
    assertEquals(
        listOf("warmup-world"),
        plugin.onTabComplete(console, command, "propeldev", arrayOf("warm")),
    )
    assertEquals(
        emptyList<String>(),
        plugin.onTabComplete(console, command, "propeldev", arrayOf("warmup-world", "")),
    )
  }

  @Test
  fun `disabling closes the socket`() {
    server.pluginManager.disablePlugin(plugin)
    assertThrows(java.net.ConnectException::class.java) { handshake("x") }
  }

  private companion object {
    /** Where the guest's metadata service is, which the companion takes for granted. */
    const val MDS_PORT = 7172
  }
}
