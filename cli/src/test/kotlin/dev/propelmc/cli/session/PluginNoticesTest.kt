package dev.propelmc.cli.session

import dev.propelmc.cli.config.RequestedMode
import dev.propelmc.cli.testing.FakeCompanion
import dev.propelmc.cli.testing.SessionTestBase
import dev.propelmc.cli.testing.writeJar
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** What a session says of plugins whose data it does not keep, or that cannot run. */
internal class PluginNoticesTest : SessionTestBase() {

  private val keep = "To keep it, name Shops in your plugin's softdepend, or use --mode native"
  private val native = "Only --mode native keeps it"

  private fun plugin(name: String, yml: String = "", file: String = "plugin.yml") {
    writeJar(file("libs/$name.jar"), file to "name: $name\n$yml")
    write("propel.toml", "plugins = [\"libs\"]\n$RECIPE")
  }

  private fun lose(vararg names: String) {
    host.behavior = FakeCompanion.Behavior(lost = names.toList())
  }

  @Test
  fun `who loses data is named once, with the way to keep it`() {
    plugin("Shops")
    lose("Shops")
    beginAndWatch()
    assertNotSaid("is lost")
    round(WATCHING) { press('s') }
    assertSaid("What Shops saved is lost: the next server does not have it. $keep")
    val before = timesSaid("What Shops saved is lost")
    round(WATCHING) { press('s') }
    assertEquals(before, timesSaid("What Shops saved is lost"))
  }

  @Test
  fun `who is named by now is told to be kept from then on`() {
    plugin("Shops")
    lose("Shops")
    beginAndWatch()
    gradle.nextMetadataFast = shop.copy(softdepend = listOf("Shops"))
    round(WATCHING) { press('s') }
    assertSaid("What Shops saved until now is lost. From here on it is kept")
    assertNotSaid("To keep it")
  }

  @Test
  fun `advice that only the server can judge is not taken back as it is followed`() {
    write("libs/Other.jar", "not a jar")
    plugin("Shops")
    lose("Shops")
    beginAndWatch()
    round(WATCHING) { press('s') }
    gradle.nextMetadataFast = shop.copy(softdepend = listOf("shops"))
    round(WATCHING) { press('s') }
    assertNotSaid("Only --mode native")
    round(WATCHING) { press('s') }
    assertSaid("What Shops saved is lost: the next server does not have it. $native")
  }

  @Test
  fun `of one that is gone there is nothing to say`() {
    plugin("Shops")
    lose("Shops")
    beginAndWatch()
    file("libs/Shops.jar").delete()
    plugin("Maps")
    round(WATCHING) { press('s') }
    assertNotSaid("What Shops saved")
  }

  @Test
  fun `naming a plugin that only a starting server loads does not help`() {
    plugin("Modern", "bootstrapper: a.B\n", file = "paper-plugin.yml")
    lose("Modern")
    beginAndWatch()
    round(WATCHING) { press('s') }
    assertSaid("What Modern saved is lost: the next server does not have it. $native")
  }

  @Test
  fun `and one that is named already is not told to be`() {
    plugin("Modern", "bootstrapper: a.B\n", file = "paper-plugin.yml")
    gradle.nextMetadataFast = shop.copy(softdepend = listOf("modern"))
    lose("Modern")
    beginAndWatch()
    round(WATCHING) { press('s') }
    assertSaid(native)
    assertNotSaid("To keep it")
  }

  @Test
  fun `a plugin that cannot start without the project's is named, as the server has it nowhere`() {
    plugin(
        "Guide",
        "bootstrapper: a.B\ndependencies: { server: { Shop: {} } }\n",
        file = "paper-plugin.yml",
    )
    beginAndWatch()
    assertSaid("Not loaded: Guide. That takes Shop to be there as the server starts")
  }

  @Test
  fun `whoever does not run is named, on every server that it does not run on`() {
    host.behavior = FakeCompanion.Behavior(notRunning = listOf("Maps", "Chat"))
    fun isSaidOf(server: String, start: () -> Unit): Boolean {
      val before = screen.writes.size
      start()
      val warning = "Not running: Maps, Chat. 'propel logs $server --from 0' says why"
      return screen.writes.drop(before).any { warning in it }
    }

    assertTrue(isSaidOf("ins_1") { beginAndWatch() })
    assertTrue(isSaidOf("ins_2") { round(WATCHING) { press('s') } })
    host.behavior = FakeCompanion.Behavior()
    assertFalse(isSaidOf("ins_3") { round(WATCHING) { press('s') } })
  }

  @Test
  fun `but nobody twice in one breath`() {
    val needsShop = "bootstrapper: a.B\ndependencies: { server: { Shop: {} } }\n"
    plugin("Guide", needsShop, file = "paper-plugin.yml")
    host.behavior = FakeCompanion.Behavior(notRunning = listOf("Guide", "Maps"))
    beginAndWatch()
    assertSaid("Not loaded: Guide. ")
    assertSaid("Not running: Maps. ")
  }

  private val warmup = "[snapshot]\nwarmup = [{ line = \"trains new\" }]\n"

  @Test
  fun `who starts too late for the warmup commands is named`() {
    plugin("Trains", "softdepend: [Shop]")
    write("propel.toml", "plugins = [\"libs\"]\n$RECIPE$warmup")
    beginAndWatch()
    assertSaid("The warmup commands ran before Trains started")
  }

  @Test
  fun `or not by name, where only the server can tell`() {
    write("libs/Trains.jar", "not a jar")
    write("propel.toml", "plugins = [\"libs\"]\n$RECIPE$warmup")
    beginAndWatch()
    assertSaid("The warmup commands ran before plugins that yours builds on, or that build on it,")
  }

  @Test
  fun `if nobody does, the commands reach everybody`() {
    plugin("Trains")
    write("propel.toml", "plugins = [\"libs\"]\n$RECIPE$warmup")
    beginAndWatch()
    assertNotSaid("The warmup commands ran before")
  }

  @Test
  fun `natively there is nothing to say`() {
    write("build/libs/shop-1.0.jar", "a jar")
    plugin("Guide", "dependencies: { server: { Shop: {} } }\n", file = "paper-plugin.yml")
    beginAndWatch(mode = RequestedMode.NATIVE)
    assertNotSaid("Not loaded")
  }
}
