package dev.propelmc.companion

import com.destroystokyo.paper.event.server.ServerExceptionEvent
import com.destroystokyo.paper.exception.ServerInternalException
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockbukkit.mockbukkit.MockBukkit
import org.mockbukkit.mockbukkit.ServerMock
import org.mockbukkit.mockbukkit.entity.PlayerMock

class ErrorCatcherTest {

  private lateinit var server: ServerMock
  private lateinit var op: PlayerMock
  private var now = 0L

  @BeforeEach
  fun setUp() {
    server = MockBukkit.mock()
    val plugin = MockBukkit.createMockPlugin("PropelDev")
    server.pluginManager.registerEvents(ErrorCatcher(plugin, clock = { now }), plugin)
    op = server.addPlayer().apply { isOp = true }
  }

  @AfterEach
  fun tearDown() {
    MockBukkit.unmock()
  }

  private fun thrownAt(vararg frames: StackTraceElement, message: String? = "boom") =
      IllegalStateException(message).apply { stackTrace = arrayOf(*frames) }

  private fun frame(line: Int, file: String? = "Main.java") =
      StackTraceElement("com.example.Main", "onJoin", file, line)

  private fun report(thrown: Throwable) {
    server.pluginManager.callEvent(ServerExceptionEvent(ServerInternalException("wrapped", thrown)))
  }

  private fun PlayerMock.chat(): List<String> =
      generateSequence { nextComponentMessage() }
          .map { PlainTextComponentSerializer.plainText().serialize(it) }
          .toList()

  @Test
  fun `ops see what the plugin threw and where`() {
    report(thrownAt(frame(12), frame(34, file = null)))
    assertEquals(
        listOf(
            "",
            "  Exception: IllegalStateException",
            "  boom",
            "    at Main.onJoin (Main.java:12)",
            "    at Main.onJoin (unknown source)",
            "",
        ),
        op.chat(),
    )
  }

  @Test
  fun `players who are not op see nothing`() {
    val guest = server.addPlayer()
    report(thrownAt(frame(1)))
    assertNull(guest.nextComponentMessage())
  }

  @Test
  fun `companion frames are left out and long traces are cut`() {
    val ours = StackTraceElement("dev.propelmc.companion.Whatever", "run", "Whatever.kt", 1)
    report(thrownAt(*Array(7) { frame(it) }, ours, message = null))
    val lines = op.chat()
    assertTrue(lines.contains("  no message"))
    assertEquals(5, lines.count { it.startsWith("    at ") })
    assertTrue(lines.contains("    ... 2 more"), lines.toString())
  }

  @Test
  fun `an exception without a cause is shown itself`() {
    server.pluginManager.callEvent(ServerExceptionEvent(ServerInternalException("bare")))
    assertTrue(op.chat().contains("  bare"))
  }

  @Test
  fun `a repeating exception is shown once per interval`() {
    report(thrownAt(frame(1)))
    assertTrue(op.chat().isNotEmpty())

    now = ErrorCatcher.REPEAT_INTERVAL_MS - 1
    report(thrownAt(frame(1)))
    assertEquals(emptyList<String>(), op.chat())

    report(thrownAt(frame(2)))
    assertTrue(op.chat().isNotEmpty(), "another place in the code is another error")

    now = ErrorCatcher.REPEAT_INTERVAL_MS
    report(thrownAt(frame(1)))
    assertTrue(op.chat().isNotEmpty(), "still failing, so worth saying again")
  }

  @Test
  fun `the memory of what was shown is bounded`() {
    repeat(ErrorCatcher.MAX_REMEMBERED) { report(thrownAt(frame(it))) }
    op.chat()
    report(thrownAt(frame(-5)))
    op.chat()
    report(thrownAt(frame(0)))
    assertTrue(op.chat().isNotEmpty(), "frame 0 was forgotten when the memory filled up")
  }

  @Test
  fun `an exception without a stack trace is still shown`() {
    report(thrownAt())
    assertTrue(op.chat().contains("  boom"))
  }
}
