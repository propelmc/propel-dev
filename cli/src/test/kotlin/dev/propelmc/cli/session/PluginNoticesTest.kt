package dev.propelmc.cli.session

import dev.propelmc.cli.config.RequestedMode
import dev.propelmc.cli.ipc.NotRunning
import dev.propelmc.cli.testing.FakeCompanion
import dev.propelmc.cli.testing.SessionTestBase
import dev.propelmc.cli.testing.writeJar
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** What a session says of plugins whose data it does not keep, or that cannot run. */
internal class PluginNoticesTest : SessionTestBase() {

  private val add = "add keep_data = [\"Shops\"] under [dev] in propel.toml"
  private val keep = "To keep it, $add, or use --mode native"
  private val native = "Only --mode native keeps it"

  private fun plugin(name: String, yml: String = "", file: String = "plugin.yml") {
    writeJar(file("libs/$name.jar"), file to "name: $name\n$yml")
    keepData()
  }

  /** The project's file, with these for its `keep_data`. */
  private fun keepData(vararg names: String) {
    val list = names.joinToString { "\"$it\"" }
    val dev = if (names.isEmpty()) "" else "[dev]\nkeep_data = [$list]\n"
    write("propel.toml", "plugins = [\"libs\"]\n$RECIPE$dev")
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
  fun `so is what has changed in the server's directory and is not kept`() {
    plugin("Maps")
    host.behavior = FakeCompanion.Behavior(lostFiles = listOf("bluemap"))
    beginAndWatch()
    round(WATCHING) { press('s') }
    assertSaid("What has changed in bluemap is lost: the next server has it as in the snapshot.")
  }

  @Test
  fun `whose data is not kept is said as the server starts, with the way to keep it`() {
    plugin("Shops")
    plugin("Maps")
    host.behavior = FakeCompanion.Behavior(unkept = listOf("Shops"))
    beginAndWatch()
    assertSaid("Data not kept:  Shops (to keep it, $add)")
    host.behavior = FakeCompanion.Behavior(unkept = listOf("Maps", "Shops"))
    round(WATCHING) { press('s') }
    val both = "add keep_data = [\"Maps\", \"Shops\"] under [dev] in propel.toml"
    assertSaid("Data not kept:  Maps, Shops (to keep it, $both)")
  }

  @Test
  fun `and so is that naming one does not help, or that it has not helped`() {
    plugin("Shops")
    plugin("Modern", "bootstrapper: a.B\n", file = "paper-plugin.yml")
    plugin("Named", "bootstrapper: a.B\n", file = "paper-plugin.yml")
    gradle.nextMetadataFast = shop.copy(softdepend = listOf("named"))
    host.behavior = FakeCompanion.Behavior(unkept = listOf("Modern", "Named", "Shops"))
    beginAndWatch()
    assertSaid(
        "Data not kept:  Shops (to keep it, $add), Modern, Named (only --mode native keeps it)"
    )
  }

  @Test
  fun `one that is named and not kept anyway is not told to be named, as only the server knows`() {
    write("libs/Other.jar", "not a jar")
    plugin("Shops")
    gradle.nextMetadataFast = shop.copy(softdepend = listOf("shops"))
    host.behavior = FakeCompanion.Behavior(unkept = listOf("Shops"))
    beginAndWatch().stop()
    val only = "Data not kept:  Shops (only --mode native keeps it)"
    assertSaid(only)

    gradle.nextMetadataFast = shop
    keepData("shops", "Gone")
    val before = timesSaid(only)
    beginAndWatch()
    assertTrue(timesSaid(only) > before)
    assertNotSaid("no such plugin")
  }

  @Test
  fun `nothing is said of it where all data is kept`() {
    plugin("Shops")
    beginAndWatch().stop()
    write("build/libs/shop-1.0.jar", "a jar")
    host.behavior = FakeCompanion.Behavior(unkept = listOf("Shops"))
    beginAndWatch(RequestedMode.NATIVE)
    assertNotSaid("Data not kept")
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
  fun `whoever follows that has the data kept from the next server on`() {
    plugin("Shops")
    plugin("Maps")
    lose("Shops")
    beginAndWatch()
    assertNotSaid("Start with it:")
    round(WATCHING) { keepData("Shops") }
    assertSaid("Start with it:  Shops (keep_data in propel.toml)")
    assertSaid("What Shops saved until now is lost. From here on it is kept")
    assertNotSaid("under [dev] in propel.toml has changed")

    lose("Maps")
    round(WATCHING) { press('s') }
    round(WATCHING) { press('s') }
    val both = "set keep_data = [\"Shops\", \"Maps\"] under [dev] in propel.toml"
    assertSaid("What Maps saved is lost: the next server does not have it. To keep it, $both, or")
  }

  @Test
  fun `a name in keep_data that is no plugin's is told once, with those that there are`() {
    plugin("Shops", "provides: [Store]")
    plugin("Maps")
    keepData("Shop", "store", "Shopz")
    beginAndWatch()
    val gone =
        "keep_data in propel.toml names Shopz: the server has no such plugin. It has Maps, Shops"
    assertSaid(gone)
    val once = timesSaid(gone)
    round(WATCHING) { press('s') }
    assertEquals(once, timesSaid(gone))
    assertNotSaid("does not work for")
  }

  @Test
  fun `keep_data does not work for a plugin that only a starting server loads`() {
    plugin("Modern", "bootstrapper: a.B\n", file = "paper-plugin.yml")
    keepData("modern")
    host.behavior = FakeCompanion.Behavior(unkept = listOf("Modern"))
    beginAndWatch()
    assertSaid(
        "keep_data does not work for Modern, which has to start with the server. " +
            "Only --mode native keeps that data"
    )
    assertSaid("Data not kept:  Modern (only --mode native keeps it)")
  }

  @Test
  fun `natively it is not needed, which is said and is no reason to stop`() {
    plugin("Shops")
    keepData("Shops", "Gone")
    write("build/libs/shop-1.0.jar", "a jar")
    beginAndWatch(RequestedMode.NATIVE)
    val notNeeded = "keep_data is not needed in native mode: it keeps all plugins' data"
    assertSaid(notNeeded)
    assertNotSaid("no such plugin")
    val once = timesSaid(notNeeded)
    round(WATCHING) { press('s') }
    assertEquals(once, timesSaid(notNeeded))
  }

  @Test
  fun `and where nothing is kept, it does nothing`() {
    write("propel.toml", "${RECIPE.replace("paper", "folia")}[dev]\nkeep_data = [\"Shops\"]\n")
    write("build/libs/shop-1.0.jar", "a jar")
    beginAndWatch()
    assertSaid("keep_data does nothing on folia: no plugin's data is kept")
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
  fun `the plugins that start with the project's are named with the reason, in their order`() {
    gradle.nextMetadataFast = shop.copy(softdepend = listOf("Trains"))
    val trains = "name: Trains\nmain: a.B\nversion: 1\napi-version: '1.20'\n"
    writeJar(
        file("libs/Trains.jar"),
        "paper-plugin.yml" to trains + "dependencies: { server: { Via: { required: false } } }",
        "plugin.yml" to trains, // Which does not say so. Paper goes by the other one.
    )
    plugin("Via")
    plugin("Signs", "depend: [Shop]")
    plugin("Maps")
    beginAndWatch()
    assertSaid(
        "Start with it:  Via (Trains builds on it), Trains (Shop builds on it), " +
            "Signs (builds on Shop)"
    )
    assertNotSaid("Maps (")
  }

  /** What is said of plugins that do not run while [start] brings up a server. */
  private fun saidOf(start: () -> Unit): List<String> {
    val before = screen.writes.size
    start()
    val said = screen.writes.drop(before).joinToString("\n")
    // The screen draws a round again whenever there is something new in it.
    return Regex("Not running: (.*?\\))")
        .findAll(said)
        .map { it.groupValues[1] }
        .distinct()
        .toList()
  }

  private fun swap() = round(WATCHING) { press('s') }

  @Test
  fun `whoever does not run is named with the error, on every server that it does not run on`() {
    val maps =
        listOf(
            "[12:00:01 ERROR]: [ModernPluginLoadingStrategy] Could not load plugin 'maps-1.jar' in " +
                "folder 'plugins'",
            "java.lang.NoClassDefFoundError: a/Missing",
        )
    host.behavior =
        FakeCompanion.Behavior(notRunning = listOf(NotRunning("Maps", "maps-1.jar")), logged = maps)

    val said = listOf("Maps (NoClassDefFoundError: a/Missing)")
    assertEquals(said, saidOf { beginAndWatch() })
    assertNotSaid("Could not load plugin 'maps-1.jar'") // That was before the log shown here.
    assertEquals(said, saidOf(::swap))
    host.behavior = FakeCompanion.Behavior()
    assertEquals(emptyList<String>(), saidOf(::swap))
  }

  @Test
  fun `an error that comes a moment after the plugins is found, too`() {
    host.behavior = FakeCompanion.Behavior(notRunning = listOf(NotRunning("Maps")))
    val late = Thread {
      while (host.calls.none { "follow=false" in it }) Thread.sleep(1)
      Thread.sleep(50)
      host.live!!.log("[12:00:01 ERROR]: Error occurred while enabling Maps v1 (Is it up to date?)")
      host.live!!.log("java.lang.IllegalStateException: no map")
    }
    late.start()

    assertEquals(listOf("Maps (IllegalStateException: no map)"), saidOf { beginAndWatch() })
  }

  @Test
  fun `one that turns itself off is named once, until something about the server changes`() {
    val off = FakeCompanion.Behavior(notRunning = listOf(NotRunning("Maps")))
    host.behavior = off
    val said = listOf("Maps (turned off, without an error in the log)")

    assertEquals(said, saidOf { beginAndWatch() })
    assertEquals(emptyList<String>(), saidOf(::swap))

    val changed = saidOf { round(WATCHING) { write("propel.toml", "$RECIPE# another one\n") } }
    assertEquals(said, changed)

    host.behavior = FakeCompanion.Behavior()
    swap()
    host.behavior = off
    assertEquals(said, saidOf(::swap), "it ran in between")
  }

  @Test
  fun `one that is not loaded is named each time, also where the log says nothing`() {
    host.behavior = FakeCompanion.Behavior(notRunning = listOf(NotRunning("Maps", "maps-1.jar")))
    val said = listOf("Maps (not loaded, without an error in the log)")
    assertEquals(said, saidOf { beginAndWatch() })
    assertEquals(said, saidOf(::swap))
  }

  @Test
  fun `but nobody twice in one breath`() {
    val needsShop = "bootstrapper: a.B\ndependencies: { server: { Shop: {} } }\n"
    plugin("Guide", needsShop, file = "paper-plugin.yml")
    host.behavior =
        FakeCompanion.Behavior(notRunning = listOf(NotRunning("Guide"), NotRunning("Maps")))
    beginAndWatch()
    assertSaid("Not loaded: Guide. ")
    assertSaid("Not running: Maps ")
    assertNotSaid("Not running: Guide")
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
