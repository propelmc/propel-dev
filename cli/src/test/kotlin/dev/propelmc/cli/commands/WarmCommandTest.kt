package dev.propelmc.cli.commands

import dev.propelmc.cli.config.PropelTomlReader
import dev.propelmc.cli.config.ServerSource
import dev.propelmc.cli.propel.PropelClient
import dev.propelmc.cli.propel.PropelTarget
import dev.propelmc.cli.testing.FakePropelHost
import dev.propelmc.cli.testing.FakePropelHost.Problem
import dev.propelmc.cli.testing.NEWEST_BUILD
import dev.propelmc.cli.testing.RenderTestBase
import dev.propelmc.cli.testing.isLayerZero
import dev.propelmc.cli.testing.leaveBuild
import dev.propelmc.cli.testing.shopMetadata
import dev.propelmc.cli.testing.testServices
import dev.propelmc.cli.testing.testWarmUp
import dev.propelmc.cli.testing.writeJar
import dev.propelmc.cli.ui.RecordingTerminal
import dev.propelmc.cli.ui.assertEmittedInOrder
import dev.propelmc.cli.ui.assertViewClosed
import java.io.IOException
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.Test

class WarmCommandTest : RenderTestBase() {

  private val host = FakePropelHost()

  @AfterEach fun endPropel() = host.close()

  /** Never on a terminal: nothing here may ask. */
  private fun newCommand(
      environment: Map<String, String> = emptyMap(),
      propel: (() -> PropelClient)? = host::client,
      newestBuild: () -> Long = { NEWEST_BUILD },
  ): Pair<WarmCommand, RecordingTerminal> {
    val (ui, terminal) = newUi(isTty = false)
    val variables = environmentOf(environment)
    val warmUp = testWarmUp(ui, home.toPath().resolve("cache"), variables, propel)
    return WarmCommand(ui, variables, testServices(warmUp, newestBuild)) to terminal
  }

  private fun writeRecipe(more: String = "", eula: Boolean = true) =
      write("propel.toml", "[server]\ntype = \"paper@26.3\"\neula = $eula\n$more")

  private fun assertRefused(
      vararg said: String,
      args: List<String> = emptyList(),
      environment: Map<String, String> = emptyMap(),
  ) {
    val (cmd, t) = newCommand(environment)
    assertEquals(14, cmd.exitCode(*args.toTypedArray()))
    t.assertEmittedInOrder(*said)
    t.assertViewClosed()
    assertEquals(emptyList<String>(), host.calls, "Propel is not even woken")
  }

  @Test
  fun `the project's server is made, and then it is there`() {
    val recipe = writeRecipe().readText()
    val (cmd, t) = newCommand()
    assertEquals(0, cmd.exitCode())
    t.assertEmittedInOrder("paper@26.3", "Snapshot ready")
    t.assertViewClosed()
    assertTrue(isLayerZero(host.recipes.single()))

    val (again, told) = newCommand()
    assertEquals(0, again.exitCode())
    told.assertEmittedInOrder("The snapshot is there already")
    assertFalse(told.writes.any { "test player" in it }, "${told.writes}")
    assertEquals(1, host.recipes.size)
    assertEquals(recipe, file("propel.toml").readText())
    assertEquals(listOf("propel.toml"), canonicalTempDir.list()!!.toList())
  }

  @Test
  fun `where a plugin may download, it is said that the session makes another one`() {
    val another =
        "If a plugin downloads what it needs, 'propel dev' makes another snapshot for that"
    val library = "a/Libraries.class" to "https://repo1.maven.org/maven2/"
    fun isSaidFor(plugin: String, egress: String = "none"): Boolean {
      val recipe = "plugins = [\"$plugin\"]\n[network]\negress = \"$egress\"\n"
      write("propel.toml", recipe + "[server]\ntype = \"paper@26.3\"\neula = true\n")
      val (cmd, t) = newCommand()
      assertEquals(0, cmd.exitCode())
      return another in t.raw
    }
    writeJar(file("libs/Perms.jar"), "plugin.yml" to "name: Perms", library)
    writeJar(file("libs/Chat.jar"), "plugin.yml" to "name: Chat")
    assertTrue(isSaidFor("libs/Perms.jar"))
    assertFalse(isSaidFor("libs/Chat.jar"))
    assertFalse(isSaidFor("libs/Perms.jar", egress = "nat"))
    assertTrue(isSaidFor("modrinth:perms@1"), "its jar is not here to tell")
  }

  @Test
  fun `with -q only the result is said, and that no test player could log in`() {
    host.joinProblem = "Members only"
    writeRecipe()
    val (cmd, t) = newCommand()
    assertEquals(0, cmd.exitCode("-q"))
    t.assertEmittedInOrder(
        "Snapshot ready",
        "waits longer: Members only",
        "--refresh",
        "warmup_join = false",
    )
    assertFalse(t.writes.any { "Server:" in it }, "${t.writes}")
  }

  @Test
  fun `a propel_toml that cannot be written ends it like any other problem`() {
    val file = writeRecipe()
    file.setWritable(false)
    assumeFalse(file.canWrite(), "root may write anywhere")
    val (cmd, t) = newCommand()
    assertEquals(1, cmd.exitCode("--refresh"))
    t.assertEmittedInOrder("Cannot go on: ${file.path}")
    t.assertViewClosed()
  }

  @Test
  fun `a newer Paper is looked for on request`() {
    writeRecipe()
    newCommand().first.exitCode()
    newCommand().first.exitCode("--refresh")
    assertEquals(2, host.recipes.size)
  }

  // ── The build of Paper ──────────────────────────────────────────────

  private fun typeAfterRefresh(type: String, vararg said: String): String {
    write("propel.toml", "# ours\n[server]\ntype = \"$type\" # Paper\neula = true\n")
    val (cmd, t) = newCommand()
    assertEquals(0, cmd.exitCode("--refresh"))
    t.assertEmittedInOrder(*said)
    assertTrue("snapshot" in t.raw.lowercase(), t.raw)
    val built = PropelTomlReader.read(host.recipes.last()).server.type
    val text = file("propel.toml").readText()
    assertEquals("# ours\n[server]\ntype = \"$built\" # Paper\neula = true\n", text)
    return built
  }

  @Test
  fun `a refresh has the project name Paper's newest build, and makes the server with it`() {
    val moved = "propel.toml names paper@26.3#133 now, no longer"
    assertEquals("paper@26.3#133", typeAfterRefresh("paper@26.3#127", "$moved paper@26.3#127"))
    assertEquals("paper@26.3#133", typeAfterRefresh("paper@26.3", "$moved paper@26.3"))
  }

  @Test
  fun `but never an older one, or one of a server that PaperMC does not make`() {
    assertEquals("paper@26.3#133", typeAfterRefresh("paper@26.3#133"))
    assertEquals("paper@26.3#140", typeAfterRefresh("paper@26.3#140"))
    assertEquals("purpur@26.3", typeAfterRefresh("purpur@26.3"))
    assertEquals("purpur@26.3#9", typeAfterRefresh("purpur@26.3#9", "purpur@26.3#9 stays"))
  }

  @Test
  fun `without a refresh the project keeps its build, and nobody is asked for another`() {
    val recipe = writeRecipe().readText()
    val (cmd, _) = newCommand(newestBuild = { error("nobody asked for it") })
    assertEquals(0, cmd.exitCode())
    assertEquals(recipe, file("propel.toml").readText())
  }

  @Test
  fun `a refresh that finds out nothing changes nothing`() {
    val recipe = writeRecipe().readText()
    val (cmd, t) = newCommand(newestBuild = { throw IOException("nobody was reached") })
    assertEquals(11, cmd.exitCode("--refresh"))
    t.assertEmittedInOrder("The newest build of paper@26.3 is not known: nobody was reached")
    assertEquals(recipe, file("propel.toml").readText())
    assertEquals(emptyList<String>(), host.calls)
  }

  @Test
  fun `nor does one for a version that PaperMC does not have, which is a mistake in the recipe`() {
    val recipe = writeRecipe().readText()
    val (cmd, t) =
        newCommand(newestBuild = { throw NoPaperException("PaperMC has no Paper", null) })
    assertEquals(14, cmd.exitCode("--refresh"))
    t.assertEmittedInOrder("PaperMC has no Paper")
    assertEquals(recipe, file("propel.toml").readText())
  }

  @Test
  fun `for a project that is yet to come it is the build that the project would get`() {
    newCommand().first.exitCode("--eula", "--paper", "paper@26.3")
    newCommand(newestBuild = { throw IOException("nobody was reached") })
        .first
        .exitCode("--eula", "--paper", "26.3")
    assertEquals(
        listOf("paper@26.3#133", "paper@26.3"),
        host.recipes.map { PropelTomlReader.read(it).server.type },
    )
  }

  @Test
  fun `the project's lock has its say`() {
    writeRecipe()
    write("propel.lock", "version = 1\n[server]\nbuild = 273\n")
    newCommand().first.exitCode()
    newCommand().first.exitCode("--paper", "26.3", "--eula")
    assertEquals(listOf(true, false), host.locks.map { "build = 273" in it })
  }

  @Test
  fun `where no session would use it there is none to make`() {
    writeRecipe()
    assertRefused("PROPEL_DEV_LAYERED=0", environment = mapOf("PROPEL_DEV_LAYERED" to "0"))
  }

  // ── The EULA ────────────────────────────────────────────────────────

  @Test
  fun `nothing starts without an accepted EULA, and nobody is asked about it`() {
    writeRecipe(eula = false)
    assertRefused("The Minecraft EULA isn't accepted", "with --eula, or with eula = true")
    assertRefused("The Minecraft EULA isn't accepted", args = listOf("--paper", "26.3"))
    file("propel.toml").delete()
    assertRefused("The Minecraft EULA isn't accepted")
  }

  @Test
  fun `one that another version's recipe accepts is not accepted for this one`() {
    writeRecipe(eula = true)
    assertRefused("The Minecraft EULA isn't accepted", args = listOf("--paper", "1.21.11"))
  }

  @Test
  fun `it can be accepted on the command line, which changes no file`() {
    val recipe = writeRecipe(eula = false).readText()
    assertEquals(0, newCommand().first.exitCode("--eula"))
    assertEquals(true, PropelTomlReader.read(host.recipes.single()).server.eula)
    assertEquals(recipe, file("propel.toml").readText())
  }

  // ── Without a project ───────────────────────────────────────────────

  @Test
  fun `without a project it is the server that one would be created with`() {
    val (cmd, t) = newCommand()
    assertEquals(0, cmd.exitCode("--paper", "26.2", "--eula"))
    t.assertEmittedInOrder("paper@26.2", "Snapshot ready")

    write(
        "propel.toml",
        StarterRecipe.text(ServerSource.Managed("26.2", NEWEST_BUILD), eula = true),
    )
    val (inProject, told) = newCommand()
    assertEquals(0, inProject.exitCode())
    told.assertEmittedInOrder("The snapshot is there already")
  }

  @Test
  fun `without a version it is the one of the build, or outside a project that of a new one`() {
    newCommand().first.exitCode("--eula")
    write("build.gradle.kts", "compileOnly(\"io.papermc.paper:paper-api:26.1.2.build.+\")")
    newCommand().first.exitCode("--eula")
    assertEquals(
        listOf("paper@26.3", "paper@26.1.2"),
        host.recipes.map { PropelTomlReader.read(it).server.type },
    )
  }

  @Test
  fun `it is the one that the last build would give a session`() {
    write("build.gradle.kts", "plugins { id(\"our-conventions\") }")
    leaveBuild(canonicalTempDir, shopMetadata().copy(paperVersion = "26.2"))
    val (cmd, t) = newCommand()
    assertEquals(0, cmd.exitCode("--eula"))
    t.assertEmittedInOrder("paper@26.2", "Snapshot ready")
    assertFalse(t.writes.any { "No Paper version found" in it })
  }

  @Test
  fun `a build that names no version is told of, as another server may be needed`() {
    write("build.gradle.kts", "plugins { id(\"our-conventions\") }")
    val (cmd, t) = newCommand()
    assertEquals(0, cmd.exitCode("--eula"))
    t.assertEmittedInOrder("No Paper version found in the build", "--paper", "Snapshot ready")
    assertEquals("paper@1.21.11", PropelTomlReader.read(host.recipes.single()).server.type)
  }

  @Test
  fun `a malformed version is a usage error`() {
    assertEquals(14, newCommand().first.exitCode("--eula", "--paper", "latest"))
    assertTrue(host.calls.isEmpty())
  }

  // ── What goes wrong ─────────────────────────────────────────────────

  @Test
  fun `a project with a server of its own is refused, but for another version`() {
    write("propel.toml", "[server]\ntype = \"paper\"\njar = \"server.jar\"\neula = true\n")
    assertRefused("the server's jar is the project's own")
    write("propel.toml", "[server]\ntype = \"folia@1.21.11\"\neula = true\n")
    assertRefused("folia cannot load a plugin late")
    assertEquals(0, newCommand().first.exitCode("--eula", "--paper", "1.21.11"))
  }

  @Test
  fun `a recipe that Propel would refuse is refused, with every problem`() {
    writeRecipe("ports = 3\nops = 4\n")
    assertRefused("propel.toml has problems", "server.ports", "server.ops")
  }

  @Test
  fun `so is one that takes a file which is not there`() {
    writeRecipe("[[files]]\nsrc = \"ops.json\"\ndest = \"ops.json\"\n")
    assertRefused("files.src: \"ops.json\" does not exist")
  }

  @Test
  fun `a port that the companion needs is the recipe's problem`() {
    writeRecipe("[network]\nports = [7173]\n")
    assertRefused("propel.toml has a problem", "7173 is reserved")
  }

  @Test
  fun `a lock or a recipe that cannot be read is named`() {
    writeRecipe()
    file("propel.lock").writeBytes(byteArrayOf(-1, -2))
    assertRefused("propel.lock cannot be read")
    file("propel.lock").delete()
    file("propel.toml").setReadable(false)
    assumeFalse(file("propel.toml").canRead(), "nothing is unreadable to this user")
    assertRefused("propel.toml cannot be read")
  }

  @Test
  fun `an address that is none is no reason to crash`() {
    writeRecipe()
    val (cmd, t) = newCommand(propel = { PropelClient(PropelTarget.parse("localhost:1"), null) })
    assertEquals(14, cmd.exitCode())
    t.assertEmittedInOrder("PROPEL_HOST is \"localhost:1\"")
    t.assertViewClosed()
  }

  @Test
  fun `what Propel does meanwhile is shown`() {
    writeRecipe()
    val (ui, terminal) = newUi()
    val warmUp = testWarmUp(ui, home.toPath().resolve("cache"), propel = host::client)
    assertEquals(0, WarmCommand(ui, environmentOf(), testServices(warmUp)).exitCode())
    assertTrue("boot: booting" in terminal.raw, terminal.raw)
  }

  @Test
  fun `without Propel it fails and says what to do`() {
    writeRecipe()
    val (cmd, t) = newCommand(propel = null)
    assertEquals(13, cmd.exitCode())
    t.assertEmittedInOrder("Propel is not set up", "propel doctor")
    t.assertViewClosed()
  }

  @Test
  fun `a build that fails is told with what the server said last`() {
    writeRecipe()
    val log = (1..20).joinToString { "\"line $it.\"" }
    val details = """{"log_tail":["fc: x"],"server_log":[$log],"problems":["server.type: none"]}"""
    host.buildProblem = { Problem("boot_failed", "it did not start", details) }
    val (cmd, t) = newCommand()
    assertEquals(11, cmd.exitCode())
    t.assertEmittedInOrder("it did not start", "line 6.", "line 20.", "server.type: none")
    assertFalse(t.writes.any { "line 5." in it }, "only the last of it")
    assertFalse(t.writes.any { "fc: x" in it }, "nor what its VM said")
    assertFalse(t.writes.any { "Snapshot ready" in it })
  }
}
