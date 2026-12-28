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
        assertEquals(listOf("\tat shop.Files.open(Files.java:7) ~[?:?]"), found.place)
      }
      for (other in listOf("shop load ab", "hop load a", "shop load", "load a", "", "/")) {
        assertNull(thrown(log, other), other)
      }
    }
  }

  @Test
  fun `an exception without a cause is named itself, also where its message goes on`() {
    val log =
        "[12:00:01 ERROR]: Command exception: /shop\njava.lang.IllegalStateException: not in\n" +
            "[1, 2]\n\tat java.base/java.util.List.of(List.java:1)\n\tat Shop.jar//a.B.c(B.java:1)"
    val found = checkNotNull(thrown(log, "shop"))
    assertEquals("java.lang.IllegalStateException: not in", found.exception)
    assertEquals(listOf("\tat Shop.jar//a.B.c(B.java:1)"), found.place, "without Java's own")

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
            // In the message of an exception, in a path, or somebody typed more.
            "[12:00:01 ERROR]: Command exception: /shop load\njava.lang.Error: no shop",
            "[12:00:01 ERROR]: Could not save plugins/shop\njava.io.IOException: plugins/shop",
            "[12:00:01 ERROR]: Command exception: /list\nshop.Problem: a command shop has",
        )
    for (said in others) assertNull(thrown("$said\n$trace", "shop"), said)
    assertNull(ThrownByCommand.of(emptyList(), "shop"))
  }

  @Test
  fun `an answer that only looks like a trace is none`() {
    val answers =
        listOf(
            "\n  at world 1, 2\n  ... and 3 more",
            "\n\tat spawn (world)",
            "\n[1, 2]\n\t... 9 more",
            "\n[12:00:01 WARN]: [Task] own problem\n\tat shop.Shop.run(Shop.java:18)",
            "",
        )
    for (it in answers) assertNull(thrown("[12:00:01 INFO]: You ran /shop$it", "shop"), it)
  }

  @Test
  fun `an entry that warns may go on`() {
    val logs =
        mapOf(
            "[12:00:01 ERROR]: Command exception: /shop" to true,
            "[12:00:01] [main/WARN]: no\njava.lang.Error: x" to true,
            "[12:00:01 ERROR]: no\n[12:00:01 INFO]: done" to false,
            "no log at all" to false,
        )
    for ((log, goesOn) in logs) assertEquals(goesOn, ThrownByCommand.mayGoOn(log.lines()), log)
  }
}
