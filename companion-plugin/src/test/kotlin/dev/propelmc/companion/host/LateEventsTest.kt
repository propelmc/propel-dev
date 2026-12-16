package dev.propelmc.companion.host

import com.destroystokyo.paper.event.server.ServerExceptionEvent
import dev.propelmc.companion.testing.recordingLogger
import org.bukkit.event.Event
import org.bukkit.event.EventException
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.server.ServerLoadEvent
import org.bukkit.plugin.Plugin
import org.bukkit.plugin.RegisteredListener
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockbukkit.mockbukkit.MockBukkit
import org.mockbukkit.mockbukkit.ServerMock

class LateEventsTest {

  private lateinit var server: ServerMock
  private lateinit var plugin: Plugin
  private val heard = mutableListOf<String>()
  private val logged = mutableListOf<String>()
  private val shown = mutableListOf<Throwable?>()

  @BeforeEach
  fun setUp() {
    server = MockBukkit.mock()
    plugin = MockBukkit.createMockPlugin("Trains")
    val watch = { _: Listener, event: Event ->
      shown += (event as ServerExceptionEvent).exception.cause
    }
    server.pluginManager.registerEvent(
        ServerExceptionEvent::class.java,
        object : Listener {},
        EventPriority.NORMAL,
        watch,
        MockBukkit.createMockPlugin("Watcher"),
    )
  }

  @AfterEach fun tearDown() = MockBukkit.unmock()

  private fun listener(plugin: Plugin = this.plugin, handle: () -> Unit) =
      RegisteredListener(
          object : Listener {},
          { _, _ -> handle() },
          EventPriority.NORMAL,
          plugin,
          false,
      )

  private fun failing(with: Throwable) = listener { throw with }

  private fun tell(vararg listeners: RegisteredListener) =
      tellLate(
          ServerLoadEvent(ServerLoadEvent.LoadType.STARTUP),
          listeners.toList(),
          server.pluginManager,
          recordingLogger(logged),
      )

  @Test
  fun `whatever one throws is reported, and the next one hears all the same`() {
    // As Paper's executors throw it, and as Bukkit's do.
    val raw = IllegalStateException("raw")
    val error = NotImplementedError("an Error")
    val wrapped = IllegalStateException("wrapped")

    tell(
        failing(raw),
        failing(error),
        failing(EventException(wrapped)),
        listener { heard += "last" },
    )

    assertEquals(listOf("last"), heard)
    assertEquals(List(3) { "Could not pass ServerLoadEvent to Trains" }, logged)
    assertEquals(listOf(raw, error, wrapped), shown, "so that it is shown in the game as well")
  }

  @Test
  fun `one that is disabled hears nothing`() {
    server.pluginManager.disablePlugin(plugin)
    tell(listener { heard += "disabled" })
    assertEquals(emptyList<String>(), heard)
  }
}
