package dev.propelmc.companion

import java.net.InetAddress
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.logging.Logger
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import org.bukkit.Bukkit
import org.bukkit.event.EventHandler
import org.bukkit.event.Listener
import org.bukkit.event.player.AsyncPlayerPreLoginEvent
import org.bukkit.event.player.AsyncPlayerPreLoginEvent.Result.ALLOWED
import org.bukkit.event.player.AsyncPlayerPreLoginEvent.Result.KICK_OTHER
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockbukkit.mockbukkit.MockBukkit

class DeployLoginLatchTest {

  @BeforeEach
  fun setUp() {
    MockBukkit.mock() // A login event makes its player's profile through the server.
  }

  @AfterEach fun tearDown() = MockBukkit.unmock()

  private fun latch(refresh: () -> Unit = {}, timeoutMs: Long = DeployLoginLatch.TIMEOUT_MS) =
      DeployLoginLatch(
          Bukkit.getPluginManager(),
          Logger.getLogger("latch"),
          refresh,
          timeoutMs,
      )

  private fun login(latch: DeployLoginLatch, name: String = "Alice"): AsyncPlayerPreLoginEvent {
    @Suppress("DEPRECATION") // The others want a connection, too.
    val event = AsyncPlayerPreLoginEvent(name, InetAddress.getLoopbackAddress(), UUID.randomUUID())
    latch.onPreLogin(event)
    return event
  }

  private fun loginLater(latch: DeployLoginLatch, name: String = "Alice") =
      CompletableFuture.supplyAsync({ login(latch, name) }) { Thread(it).start() }

  private fun CompletableFuture<AsyncPlayerPreLoginEvent>.result() =
      get(5, TimeUnit.SECONDS).loginResult

  private fun awaitHeld(latch: DeployLoginLatch, count: Int) {
    val deadline = System.currentTimeMillis() + 5_000
    while (latch.held != count) {
      check(System.currentTimeMillis() < deadline) { "${latch.held} logins are held, not $count" }
      Thread.sleep(2)
    }
  }

  @Test
  fun `nobody waits when nothing was announced`() {
    val latch = latch()
    assertEquals(ALLOWED, login(latch).loginResult)

    latch.observe(1, pending = false)
    assertEquals(ALLOWED, login(latch).loginResult)
  }

  @Test
  fun `every login waits until the deploy is complete, and then joins`() {
    val latch = latch()
    latch.observe(1, pending = true)
    val logins = List(20) { loginLater(latch, "Player$it") }
    awaitHeld(latch, 20)
    assertFalse(logins.any { it.isDone })

    latch.complete()

    assertEquals(List(20) { ALLOWED }, logins.map { it.result() })
    assertEquals(0, latch.held)
    assertEquals(ALLOWED, login(latch).loginResult, "later logins do not wait")
  }

  @Test
  fun `a failed deploy turns away who waits, and who comes later at once`() {
    val latch = latch()
    latch.observe(1, pending = true)
    val waiting = loginLater(latch)
    awaitHeld(latch, 1)

    latch.fail()

    val event = waiting.get(5, TimeUnit.SECONDS)
    assertEquals(KICK_OTHER, event.loginResult)
    assertEquals(
        "Propel Dev: plugin failed to load — check terminal",
        PlainTextComponentSerializer.plainText().serialize(event.kickMessage()),
    )
    assertEquals(KICK_OTHER, login(latch).loginResult)
  }

  @Test
  fun `a deploy that completes after it failed opens the door again`() {
    val latch = latch()
    latch.observe(1, pending = true)
    latch.fail()

    latch.complete()

    assertEquals(ALLOWED, login(latch).loginResult)
  }

  @Test
  fun `a login waits no longer than the limit`() {
    val latch = latch(timeoutMs = 200)
    latch.observe(1, pending = true)
    val start = System.nanoTime()

    assertEquals(KICK_OTHER, login(latch).loginResult)

    val waitedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
    assertTrue(waitedMs in 190..3_000, "waited $waitedMs ms")
    // Only that login gave up: the deploy may still complete for the next one.
    val next = loginLater(latch)
    awaitHeld(latch, 1)
    latch.complete()
    assertEquals(ALLOWED, next.result())
    assertTrue(DeployLoginLatch.TIMEOUT_MS < 30_000, "Minecraft gives a login up by then")
  }

  @Test
  fun `Propel's warmup join never waits, nor asks for the metadata`() {
    val refreshes = AtomicInteger()
    val latch = latch({ refreshes.incrementAndGet() })
    latch.observe(1, pending = true)

    assertEquals(ALLOWED, login(latch, "PropelWarmup").loginResult)
    latch.fail()
    assertEquals(ALLOWED, login(latch, "PropelWarmup").loginResult)
    assertEquals(0, refreshes.get())
  }

  @Test
  fun `a new version arms it again`() {
    val latch = latch()
    latch.observe(1, pending = true)
    latch.complete()
    latch.observe(1, pending = true)
    assertEquals(ALLOWED, login(latch).loginResult, "the same version says nothing new")

    latch.observe(2, pending = true)

    val waiting = loginLater(latch)
    awaitHeld(latch, 1)
    latch.observe(1, pending = false)
    assertFalse(waiting.isDone, "an older version counts for nothing")
    latch.observe(3, pending = false)
    assertEquals(ALLOWED, waiting.result(), "one without a deploy lets everybody in")
  }

  @Test
  fun `the login itself finds out about a deploy`() {
    var latch: DeployLoginLatch? = null
    latch = latch({ latch!!.observe(4, pending = true) })

    val waiting = loginLater(latch)

    awaitHeld(latch, 1)
    latch.complete()
    assertEquals(ALLOWED, waiting.result())
  }

  /** A plugin that loads a player's data as they log in. */
  class Profiles(private val loaded: MutableList<String>) : Listener {
    @EventHandler
    fun onPreLogin(event: AsyncPlayerPreLoginEvent) {
      loaded += event.name
    }
  }

  @Test
  fun `a plugin that came while a login was held hears of it, and one that was there only once`() {
    val (early, late) = mutableListOf<String>() to mutableListOf<String>()
    val manager = Bukkit.getPluginManager()
    val plugin = MockBukkit.createMockPlugin("Profiles")
    manager.registerEvents(Profiles(early), plugin)
    val latch = latch()
    latch.observe(1, pending = true)
    val waiting = loginLater(latch)
    awaitHeld(latch, 1)

    manager.registerEvents(Profiles(late), plugin)
    latch.complete()

    assertEquals(ALLOWED, waiting.result())
    assertEquals(listOf("Alice"), late)
    assertEquals(emptyList<String>(), early, "Bukkit calls this one")
    login(latch, "Bob")
    assertEquals(listOf("Alice"), late, "Bukkit has it on the list by now")
  }
}
