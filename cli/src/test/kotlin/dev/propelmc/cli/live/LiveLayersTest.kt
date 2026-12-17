package dev.propelmc.cli.live

import com.google.gson.JsonElement
import dev.propelmc.cli.config.ModeSelection
import dev.propelmc.cli.config.PropelTomlReader
import dev.propelmc.cli.config.ReloadMode
import dev.propelmc.cli.config.SnapshotTuning
import dev.propelmc.cli.gradle.ProjectMetadata
import dev.propelmc.cli.propel.HostAddress
import dev.propelmc.cli.propel.PropelClient
import dev.propelmc.cli.propel.PropelConnection
import dev.propelmc.cli.propel.Snapshot
import dev.propelmc.cli.server.BaseSnapshots
import dev.propelmc.cli.server.Builder
import dev.propelmc.cli.server.DevCache
import dev.propelmc.cli.server.EmbeddedJars
import dev.propelmc.cli.server.LayerPolicy
import dev.propelmc.cli.server.LayerZeroWarmer
import dev.propelmc.cli.session.BackgroundLayerWarmer
import dev.propelmc.cli.session.SessionLimits
import dev.propelmc.cli.testing.SessionTestBase
import dev.propelmc.cli.testing.freePort
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test

/**
 * Whole sessions against the Propel on this machine, whose snapshot is made in layers. Only Gradle
 * is left out: the test writes the classes. `./gradlew :cli:liveTest` runs it; the gate does not.
 *
 * The project's plugin depends on [LivePlugin.LIBRARY], which waits for its data, and that one on
 * [LivePlugin.STARTER], which the snapshot runs.
 */
@Tag("live")
internal class LiveLayersTest : SessionTestBase() {

  override val limits = SessionLimits()
  override val embedded = EmbeddedJars.load()
  override val tuning = SnapshotTuning.ofThisMachine()
  override val patienceMs = 300_000L

  private val paper = System.getProperty("propel.live.paper")
  private val port = freePort()
  private val classes by lazy { file("build/live/classes").toPath() }
  private val metadata by lazy {
    ProjectMetadata(
        jarPath = "build/libs/live.jar",
        paperApiVersion = "1.21",
        mainClass = LivePlugin.mainClassOf(LivePlugin.NAME),
        pluginName = LivePlugin.NAME,
        projectDir = project.path,
        version = "1.0",
        depend = listOf(LivePlugin.LIBRARY),
        classesDirs = listOf(classes.toString()),
        resourcesDir = file("build/live/resources").path,
    )
  }

  /** Small, so that it fits beside whatever else runs. */
  private val recipe =
      """
      plugins = ["libs/starter.jar", "libs/library.jar"]

      [server]
      type = "paper@$paper"
      eula = true

      [server.properties]
      online-mode = false
      level-type = "minecraft:flat"

      [[files]]
      src = "dev/starter.yml"
      dest = "plugins/${LivePlugin.STARTER}/config.yml"

      [vm]
      memory_mib = 1280

      [java]
      heap = "640M"

      [network]
      egress = "${System.getProperty("propel.live.egress")}"
      """
          .trimIndent()

  private var mark = 0

  @BeforeEach
  fun setUpPlugins() {
    write("propel.toml", recipe)
    write("dev/starter.yml", "greeting: hello\n")
    write("build/live/resources/plugin.yml", LivePlugin.yml)
    library("1", isMapped = true)
    LivePlugin.writeClass(classes, goodbye = "1")
    gradle.nextMetadataFast = metadata
  }

  private fun library(version: String, isMapped: Boolean) {
    LivePlugin.writeLibrary(
        file("libs/library.jar").toPath(),
        "depend: [${LivePlugin.STARTER}]\n",
        isMapped,
        others = mapOf("version.txt" to version),
    )
  }

  /**
   * Does something and waits until the session is done with it. Prints what it said to it. The
   * footer is no sign of that here, as it is drawn again with each line of the server's log.
   */
  private fun <T> timed(step: String, act: () -> T): T {
    mark = screen.writes.size
    val start = System.nanoTime()
    val result = act()
    awaiting("end of \"$step\"") {
      said().any { it.startsWith("total ") || it.startsWith(WAITING) }
    }
    println("%-52s %7d ms".format(step, (System.nanoTime() - start) / 1_000_000))
    said().filter { "✓" in it || "Built as" in it }.distinct().forEach { println("  $it") }
    return result
  }

  /** The lines of the last step, without their colors. */
  private fun said(): List<String> =
      screen.writes.drop(mark).flatMap(String::lines).map { COLORS.replace(it, "").trim() }

  /** In the server's log, or from the session itself. */
  private fun assertHeard(text: String) {
    val deadline = System.nanoTime() + LOG_DELAY_NS
    while (said().none { text in it } && System.nanoTime() < deadline) Thread.sleep(20)
    val all = said().distinct().joinToString("\n")
    assertTrue(text in all, "\"$text\" is not in:\n$all")
  }

  private fun assertUnheard(text: String) =
      assertTrue(said().none { text in it }, "\"$text\" is in:\n${said().joinToString("\n")}")

  private fun saved() = write("src/main/java/Live.java", "${System.nanoTime()}")

  private fun beginHere(smartCold: Boolean = false): Running =
      begin(
          isTty = false,
          port = port,
          smartCold = smartCold,
          propel = { PropelConnection().open(::println) },
      )

  /** How long a player waits who comes to a server that is ready. */
  private fun join() {
    val login = MinecraftLogin(HostAddress("127.0.0.1", port))
    val protocol = login.protocol()
    val start = System.nanoTime()
    assertSame(MinecraftLogin.Answer.Accepted, login.login("Player", protocol))
    println("%-52s %7d ms".format("a player joins", (System.nanoTime() - start) / 1_000_000))
  }

  @Test
  fun `a project's server is made in layers, and each reload starts from them`() {
    val version = System.nanoTime().toString() // So that no earlier run has made the upper one.
    LivePlugin.writeStarter(file("libs/starter.jar").toPath(), version)
    try {
      val first = timed("the first session, both layers") { beginHere() }
      assertHeard("checkpoint: taking the snapshot")
      assertUnheard("Built as a whole")
      assertHeard("${LivePlugin.LIBRARY_KNEW}null")
      assertHeard("${LivePlugin.FOUND}AIR")
      assertHeard("${LivePlugin.STARTER_KNOWS}hello")
      join()

      timed("a method body") {
        LivePlugin.writeClass(classes, goodbye = "2")
        saved()
      }
      assertHeard("Patched 1 class (instant)")

      timed("a method more") {
        LivePlugin.writeClass(classes, goodbye = "3", others = listOf("more"))
        saved()
      }
      assertHeard("${LivePlugin.GOODBYE}2") // So the patch was what ran there.
      assertHeard("${LivePlugin.LIBRARY_KNEW}yes")
      assertHeard("${LivePlugin.FOUND}GOLD_BLOCK")
      assertHeard("${LivePlugin.FOUND_IN_NETHER}GOLD_BLOCK")
      join()

      timed("another build of the library") { library("2", isMapped = true) }
      assertHeard("${LivePlugin.LIBRARY_KNEW}yes")
      assertUnheard("checkpoint:")

      first.stop()
      file("build/propel").mkdirs()
      leaveBuildOf(metadata)
      val second = timed("the next session") { beginHere() }
      assertHeard("Base snapshot found")
      assertUnheard("checkpoint:")
      assertHeard("${LivePlugin.FOUND}GOLD_BLOCK")
      join()

      timed("a file of the plugin in the snapshot") {
        write("dev/starter.yml", "greeting: another one\n")
      }
      assertHeard("checkpoint: taking the snapshot")
      assertHeard("${LivePlugin.STARTER_KNOWS}another one")
      assertHeard("${LivePlugin.FOUND}GOLD_BLOCK")
      second.stop()
    } finally {
      endSessions()
      removeUpperLayers()
    }
  }

  @Test
  fun `a project that finds neither layer starts as a whole, and goes on in layers`() {
    val version = System.nanoTime().toString() // So that no earlier run has made any of it.
    write(
        "propel.toml",
        recipe.replace("[server.properties]", "[server.properties]\nmotd = \"$version\""),
    )
    LivePlugin.writeStarter(file("libs/starter.jar").toPath(), version)
    try {
      val first = timed("the first session, neither layer there") { beginHere(smartCold = true) }
      assertHeard("Built as a whole: faster the first time")
      assertUnheard("checkpoint:")
      assertHeard("${LivePlugin.FOUND}AIR")
      awaiting("warm-up") { warmers().isNotEmpty() }

      timed("a method more, while layer 0 is made") {
        LivePlugin.writeClass(classes, goodbye = "2", others = listOf("more"))
        saved()
      }
      assertHeard("${LivePlugin.FOUND}GOLD_BLOCK")
      val start = System.nanoTime()
      awaiting("layer 0") { warmers().isEmpty() }
      println("%-52s %7d ms".format("the rest of layer 0", (System.nanoTime() - start) / 1_000_000))
      assertUnheard("Built as a whole")
      PropelConnection().open(::println).use {
        assertTrue(warmer.warm(it, warmer.order(readRecipe(), lock = null)).alreadyWarm)
      }

      timed("the first change that takes the layers") {
        write("dev/starter.yml", "greeting: another one\n")
      }
      assertHeard("checkpoint: taking the snapshot")
      assertUnheard("Built as a whole")
      assertHeard("${LivePlugin.STARTER_KNOWS}another one")
      assertHeard("${LivePlugin.LIBRARY_KNEW}yes")
      assertHeard("${LivePlugin.FOUND}GOLD_BLOCK")
      join()
      first.stop()

      timed("the next session") { beginHere(smartCold = true) }.stop()
      assertHeard("Base snapshot found")
    } finally {
      endSessions()
      removeUpperLayers()
      write("dev/starter.yml", "greeting: hello\n")
      remove(LayerPolicy.NEVER)
      val order = warmer.order(readRecipe(), lock = null)
      DevCache(cacheDir).snapshotIds.find(order.digest)?.let { id ->
        PropelConnection().open(::println).use { it.removeSnapshot(id) }
      }
    }
  }

  /** As `propel dev warm` has it, which knows the recipe alone. */
  private val warmer by lazy {
    LayerZeroWarmer(project.toPath(), embedded, DevCache(cacheDir), tuning)
  }

  private fun warmers() =
      Thread.getAllStackTraces().keys.filter { it.name == BackgroundLayerWarmer.THREAD }

  private fun readRecipe() = checkNotNull(PropelTomlReader.readProject(project))

  /** Nobody else has any use for them, and each has the memory of a server in it. */
  private fun removeUpperLayers() {
    for (greeting in listOf("hello", "another one")) {
      write("dev/starter.yml", "greeting: $greeting\n")
      remove(LayerPolicy.ALWAYS)
    }
  }

  /** The snapshot that a session with this [policy] would start from now, if there is one. */
  private fun remove(policy: LayerPolicy) {
    val snapshots = BaseSnapshots(project.toPath(), embedded, DevCache(cacheDir), tuning, policy)
    val dynamic = ModeSelection(ReloadMode.DYNAMIC, null, instant = true)
    PropelConnection().open(::println).use { propel ->
      snapshots
          .remembered(readRecipe(), metadata, dynamic)
          ?.let { snapshots.look(propel, it) }
          ?.let { propel.removeSnapshot(it.id) }
    }
  }

  /** As one that `propel build` wrote, with something in it that only concerns the project. */
  private fun lockOf(snapshot: Snapshot): String {
    val server = checkNotNull(snapshot.lock).getAsJsonObject("server")
    val (tables, values) = server.entrySet().partition { it.value.isJsonObject }
    fun table(name: String, entries: Collection<Map.Entry<String, JsonElement>>) =
        entries.joinToString("\n", "[$name]\n", "\n") { "${it.key} = ${it.value}" }
    return "version = 1\nrecipe_hash = \"sha256:${"1".repeat(64)}\"\n\n" +
        table("server", values) +
        tables.joinToString("") { table("server.${it.key}", it.value.asJsonObject.entrySet()) } +
        "\n[[files]]\nsrc = \"a\"\ndest = \"b\"\nsha256 = \"${"2".repeat(64)}\"\n"
  }

  @Test
  fun `a lock pins the server of the bottom layer, and makes no other one of it`() {
    val (server, files) = recipe.substringAfter("\n").split("[[files]]")
    write("propel.toml", server + "[vm]" + files.substringAfter("[vm]"))
    val dynamic = ModeSelection(ReloadMode.DYNAMIC, null, instant = true)
    val builder = Builder("live-layers", isBeside = false, 0, 0, connectMs = 0, installMs = 0)
    fun bottom(propel: PropelClient): Snapshot {
      val cache = DevCache(cacheDir).withoutSnapshots()
      val snapshots = BaseSnapshots(project.toPath(), embedded, cache, tuning, LayerPolicy.ALWAYS)
      val recipe = checkNotNull(PropelTomlReader.readProject(project))
      val prepared = snapshots.prepare(propel, recipe, metadata, dynamic, builder)
      assertTrue(prepared.base.isLayered, prepared.base.notLayered)
      return prepared.base.snapshot
    }
    PropelConnection().open(::println).use { propel ->
      val first = bottom(propel)
      write("propel.lock", lockOf(first))
      assertEquals(first.id, bottom(propel).id)
    }
  }

  @Test
  fun `a project whose plugins cannot come late has its server built as a whole`() {
    val translates = paper.startsWith("1.21")
    library("1", isMapped = !translates)
    LivePlugin.writeStarter(file("libs/starter.jar").toPath(), "1", needsToStart = !translates)
    val session = timed("a session without layers") { beginHere() }
    assertHeard(
        if (translates) "Built as a whole: Paper first has to translate library.jar"
        else "Built as a whole: '${LivePlugin.STARTER}' did not enable"
    )
    assertHeard("${LivePlugin.STARTER_KNOWS}hello")

    timed("a method more") {
      LivePlugin.writeClass(classes, goodbye = "2", others = listOf("more"))
      saved()
    }
    assertHeard("${LivePlugin.FOUND}GOLD_BLOCK")
    assertUnheard("Built as a whole")
    assertEquals(null, session.failure)
    session.stop()
  }

  private companion object {
    /** Its log may be a moment behind. */
    const val LOG_DELAY_NS = 5_000_000_000L
    val COLORS = Regex("\u001B\\[[0-9;?]*[A-Za-z]")
  }
}
