package dev.propelmc.cli.session

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class ThrownByCommandTest {

  private fun thrown(log: String, command: String) = ThrownByCommand.of(log.lines(), command)

  /** What a server logs for a command that threw, by the words of each. */
  private fun logOf(said: String) =
      """
      |[12:00:01 INFO]: about to throw
      |$said
      |	at shop.Shop.onCommand(Shop.java:18) ~[?:?]
      |Caused by: java.lang.RuntimeException: java.io.IOException: no: file
      |	at shop.Shop.load(Shop.java:9) ~[?:?]
      |	... 9 more
      |Caused by: java.io.IOException: no: file
      |	at shop.Files.open(Files.java:7) ~[?:?]
      |	... 10 more
      |[12:00:01 INFO]: An unexpected error
      """
          .trimMargin()

  @Test
  fun `a command that threw is known on every server`() {
    val bukkit =
        "org.bukkit.command.CommandException: Unhandled exception executing command 'shop' in plugin Shop v1"
    val servers =
        listOf(
            "[12:00:01 ERROR]: Command exception: /shop load a\n$bukkit",
            "[12:00:01 WARN]: Unexpected exception while parsing console command \"shop load a\"\n$bukkit",
            "[12:00:01 ERROR]: An error occurred while running this command.\n" +
                "java.util.concurrent.CompletionException: java.lang.RuntimeException: Unable to " +
                "invoke command shop load a for com.velocitypowered.proxy.console.VelocityConsole@7",
        )
    for (log in servers.map(::logOf)) {
      for (command in listOf("shop load a", "/shop load a", " shop load a ")) {
        val found = checkNotNull(thrown(log, command)) { log }
        assertEquals("java.io.IOException: no: file", found.exception)
        val where = listOf("\tat shop.Files.open(Files.java:7) ~[?:?]", "\t... 10 more")
        assertEquals(where, found.place)
      }
      assertNull(thrown(log, "shop load ab"))
      assertNull(thrown(log, "hop load a"))
    }
  }

  @Test
  fun `an exception without a cause is named itself, also where its trace is cut off`() {
    val log = "[12:00:01 ERROR]: Command exception: /shop\njava.lang.IllegalStateException: one"
    for (rest in listOf("", "\ntwo\n\tat a.B.c(B.java:1)")) {
      assertEquals("java.lang.IllegalStateException: one", thrown(log + rest, "shop")?.exception)
    }
    val bare = thrown("java.lang.Error: /shop\n\tat a.B.c(B.java:1)", "shop")
    assertEquals("java.lang.Error: /shop", bare?.exception)
  }

  @Test
  fun `an exception of something else is not the command's`() {
    val trace = "java.lang.IllegalStateException: no\n\tat shop.Shop.run(Shop.java:18) ~[?:?]"
    val others =
        listOf(
            // Caught and logged, by the plugin that the command is named after too.
            "[12:00:01 ERROR]: [Shop] own problem",
            "[12:00:01 ERROR]: [shop] own problem",
            "[12:00:01] [Server thread/ERROR]: [shop] own problem",
            "[12:00:01 WARN]: [Shop] Task #2 for Shop v1 generated an exception",
        )
    for (said in others) assertNull(thrown("$said\n$trace", "shop"), said)
    assertNull(thrown("[12:00:01 INFO]: Unknown command\n[12:00:01 INFO]: shop<--[HERE]", "shop"))
    assertNull(thrown("[12:00:01 ERROR]: Command exception: /shop", "shop"), "what was asked for")
    assertNull(ThrownByCommand.of(emptyList(), "shop"))
  }
}
