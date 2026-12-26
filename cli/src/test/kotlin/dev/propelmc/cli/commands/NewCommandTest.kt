package dev.propelmc.cli.commands

import dev.propelmc.cli.Versions
import dev.propelmc.cli.config.PropelTomlReader
import dev.propelmc.cli.testing.FakePropelHost
import dev.propelmc.cli.testing.NEWEST_BUILD
import dev.propelmc.cli.testing.RenderTestBase
import dev.propelmc.cli.testing.isLayerZero
import dev.propelmc.cli.testing.testServices
import dev.propelmc.cli.testing.testWarmUp
import dev.propelmc.cli.ui.RecordingTerminal
import dev.propelmc.cli.ui.assertEmittedInOrder
import dev.propelmc.cli.ui.assertViewClosed
import java.io.IOException
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

class NewCommandTest : RenderTestBase() {

  private val userName = System.getProperty("user.name")

  @BeforeEach
  fun nameTheUser() {
    System.setProperty("user.name", "Alex")
  }

  @AfterEach
  fun restoreUserName() {
    System.setProperty("user.name", userName)
  }

  private fun newCommand(
      keys: String = "",
      isTty: Boolean = true,
      scaffolder: ProjectScaffolder = ProjectScaffolder(),
      host: FakePropelHost? = null,
      newestBuild: () -> Long = { NEWEST_BUILD },
  ): Pair<NewCommand, RecordingTerminal> {
    val (ui, terminal) = newUi(keys, isTty)
    val warmUp = testWarmUp(ui, home.toPath().resolve("cache"), propel = host?.let { it::client })
    val services = testServices(warmUp, newestBuild)
    return NewCommand(ui, newPrompts(terminal), environmentOf(), services, scaffolder) to terminal
  }

  private fun recipe(project: String) = PropelTomlReader.readProject(file(project))!!

  // ── With --warm ─────────────────────────────────────────────────────

  @Test
  fun `the snapshot can be made right away, and is the one that the project needs`() {
    FakePropelHost().use { host ->
      val (cmd, t) = newCommand(isTty = false, host = host)
      assertEquals(0, cmd.exitCode("shop", "--eula", "--warm", "--paper", "26.3"))
      t.assertEmittedInOrder("Shop is ready", "Snapshot ready", "propel")
      t.assertViewClosed()
      assertTrue(isLayerZero(host.recipes.single()))

      val (again, told) = newCommand(isTty = false, host = host)
      assertEquals(0, again.exitCode("other", "--eula", "--warm", "--paper", "26.3"))
      told.assertEmittedInOrder("The snapshot is there already")
      assertEquals(1, host.recipes.size)
    }
  }

  @Test
  fun `not without an accepted EULA, which the flag does not stand for`() {
    FakePropelHost().use { host ->
      val (cmd, t) = newCommand(host = host)
      assertEquals(0, cmd.exitCode("shop", "--warm"))
      t.assertEmittedInOrder(
          "Shop is ready",
          "No snapshot was made: The Minecraft EULA isn't accepted",
          "with eula = true in propel.toml",
      )
      assertEquals(false, recipe("shop").server.eula)
      assertEquals(emptyList<String>(), host.calls)
    }
  }

  @Test
  fun `an EULA that was accepted at the prompt counts`() {
    FakePropelHost().use { host ->
      val (cmd, t) = newCommand(ENTER.repeat(5) + DOWN + ENTER, host = host)
      val wasRaw = mutableListOf<Boolean>()
      host.buildProblem = { _ -> null.also { wasRaw += t.isRaw } }
      assertEquals(0, cmd.exitCode("--warm"))
      t.assertEmittedInOrder("My Plugin is ready", "Snapshot ready")
      assertEquals(1, t.rawModeEntries)
      assertEquals(listOf(false), wasRaw, "Ctrl-C ends it")
    }
  }

  @Test
  fun `the project is there also when Propel is not`() {
    val (cmd, t) = newCommand()
    assertEquals(0, cmd.exitCode("shop", "--eula", "--warm"))
    t.assertEmittedInOrder(
        "Shop is ready",
        "No snapshot was made: Propel is not set up",
        "propel doctor",
    )
    assertTrue(file("shop/propel.toml").isFile)
  }

  @Test
  fun `nobody warms anything who was not asked to`() {
    FakePropelHost().use { host ->
      assertEquals(0, newCommand(host = host).first.exitCode("shop", "--eula"))
      assertEquals(emptyList<String>(), host.calls)
    }
  }

  // ── With a directory: no questions ──────────────────────────────────

  @Test
  fun `a directory alone is enough`() {
    val (cmd, t) = newCommand()

    assertEquals(0, cmd.exitCode("my-plugin"))

    assertTrue(file("my-plugin/src/main/java/me/alex/myplugin/MyPlugin.java").isFile)
    assertTrue(file("my-plugin/gradlew").canExecute())
    assertEquals("paper@26.3#133", recipe("my-plugin").server.type)
    assertEquals(false, recipe("my-plugin").server.eula, "never accepted on the user's behalf")
    t.assertEmittedInOrder(
        "My Plugin is ready",
        "cd my-plugin",
        "propel dev",
        "propel box start",
        "eula = true",
    )
    t.assertViewClosed()
  }

  @Test
  fun `every option reaches the project`() {
    val (cmd, t) = newCommand()

    assertEquals(
        0,
        cmd.exitCode(
            "plugins/Shop",
            "--name",
            "The Shop",
            "--paper",
            "26.3",
            "--author",
            "J. Doe",
            "--kotlin",
            "--eula",
        ),
    )

    val main = file("plugins/Shop/src/main/kotlin/me/jdoe/shop/Shop.kt").readText()
    assertTrue(main.contains("\"The Shop enabled!\""), main)
    val plugin = file("plugins/Shop/src/main/resources/plugin.yml").readText()
    assertTrue(plugin.contains("J. Doe"), plugin)
    val build = file("plugins/Shop/build.gradle.kts").readText()
    assertTrue(build.contains("paper-api:26.3.build.+"), build)
    assertEquals("paper@26.3#133", recipe("plugins/Shop").server.type)
    assertEquals(true, recipe("plugins/Shop").server.eula)
    assertFalse(t.writes.any { it.contains("EULA") }, "nothing is left to accept")
  }

  @Test
  fun `the version can be given as propel_toml has it, also with a build`() {
    for ((given, type) in
        listOf(
            "26.3" to "paper@26.3#133",
            "paper@26.3" to "paper@26.3#133",
            "paper@26.3#127" to "paper@26.3#127",
            "1.21.11-rc3#5" to "paper@1.21.11-rc3#5",
        )) {
      assertEquals(0, newCommand().first.exitCode("shop", "--paper", given))
      assertEquals(type, recipe("shop").server.type)
      assertTrue(file("shop").deleteRecursively())
    }
    for (wrong in listOf("folia@26.3", "26", "latest", "26.3#0", "26.3#", "paper@")) {
      assertEquals(14, newCommand().first.exitCode("shop", "--paper", wrong), wrong)
    }
    assertFalse(file("shop").exists())
  }

  @Test
  fun `a version that nobody has tried a new project with is said so`() {
    val (cmd, t) = newCommand()
    assertEquals(0, cmd.exitCode("old", "--paper", "1.20.4"))
    t.assertEmittedInOrder("Old is ready", "were only tried with Paper 26.3 and 1.21.11")
    for (version in Versions.PAPER) {
      val (known, told) = newCommand()
      assertEquals(0, known.exitCode("on-$version", "--paper", version))
      assertFalse(told.writes.any { "only tried" in it }, version)
    }
  }

  @Test
  fun `the workflow and AGENTS_md can be left out`() {
    assertEquals(0, newCommand().first.exitCode("with"))
    assertEquals(0, newCommand().first.exitCode("without", "--no-ci"))
    for (path in listOf("AGENTS.md", ".github/workflows/test.yml")) {
      assertTrue(file("with/$path").isFile, path)
      assertFalse(file("without/$path").exists(), path)
    }
  }

  @Test
  fun `in a larger repository there is no workflow, as GitHub would never run it`() {
    val note = "It has no GitHub workflow"
    val (alone, told) = newCommand()
    assertEquals(0, alone.exitCode("alone"))
    assertFalse(told.raw.contains(note))
    // In a worktree, it is a file.
    write("mono/.git", "gitdir: elsewhere")

    val (cmd, t) = newCommand()
    assertEquals(0, cmd.exitCode("mono/plugins/shop"))

    t.assertEmittedInOrder("Shop is ready", note)
    assertFalse(file("mono/plugins/shop/.github").exists())
    assertTrue(file("mono/plugins/shop/AGENTS.md").isFile)
    val (quiet, without) = newCommand()
    assertEquals(0, quiet.exitCode("mono/plugins/other", "--no-ci"))
    assertFalse(without.raw.contains(note), "nobody asked for one")
  }

  @Test
  fun `where nobody can say which build is the newest, there is a project all the same`() {
    val (cmd, t) = newCommand(newestBuild = { throw IOException("nobody was reached") })

    assertEquals(0, cmd.exitCode("shop"))

    assertEquals("paper@26.3", recipe("shop").server.type)
    t.assertEmittedInOrder(
        "names no build of Paper: nobody was reached",
        "'propel dev warm --refresh' adds it",
        "Shop is ready",
    )
  }

  @Test
  fun `a version that PaperMC does not have makes no project`() {
    val none = NoPaperException("PaperMC has no Paper 1.21.2", wayOut = null)
    val (cmd, t) = newCommand(newestBuild = { throw none })

    assertEquals(14, cmd.exitCode("shop", "--paper", "1.21.2"))

    t.assertEmittedInOrder("PaperMC has no Paper 1.21.2")
    assertFalse(t.raw.contains("warm --refresh"), t.raw)
    assertFalse(file("shop").exists())
  }

  @Test
  fun `one with experimental builds alone makes one, with what is left to do`() {
    val experimental = NoPaperException("only experimental builds", "name one of those")
    val (cmd, t) = newCommand(newestBuild = { throw experimental })

    assertEquals(0, cmd.exitCode("shop", "--paper", "26.4"))

    assertEquals("paper@26.4", recipe("shop").server.type)
    t.assertEmittedInOrder("only experimental builds", "name one of those", "Shop is ready")
    assertFalse(t.raw.contains("warm --refresh"), "it would find none either")
  }

  @Test
  fun `no class is called as one that its file uses`() {
    val names = listOf("test" to "TestMain", "java-plugin" to "JavaPluginMain")
    for ((directory, main) in names + ("command" to "CommandMain") + ("string" to "StringMain")) {
      assertEquals(0, newCommand().first.exitCode(directory))
      val source = file("$directory/src/main/java/me/alex/${directory.replace("-", "")}/$main.java")
      assertTrue(source.isFile, "$source")
    }
  }

  @Test
  fun `names that cannot be used are refused before anything is written`() {
    write("taken/file", "x")
    for ((name, message) in
        listOf(
            "taken" to "taken already exists",
            "123" to "start with a letter",
            "---" to "start with a letter",
        )) {
      val (cmd, t) = newCommand()
      assertEquals(14, cmd.exitCode("--eula", "--", name), name)
      assertTrue(t.writes.any { it.contains(message) }, "$name: ${t.writes}")
    }
    assertEquals(listOf("taken"), canonicalTempDir.list()!!.toList())
  }

  @Test
  fun `a malformed Paper version is a usage error`() {
    assertEquals(14, newCommand().first.exitCode("x", "--paper", "latest"))
    assertEquals(14, newCommand().first.exitCode("x", "--paper", "1.21.4\" evil"))
    assertFalse(file("x").exists())
  }

  @Test
  fun `a package never contains a reserved word and always has an owner`() {
    assertEquals(0, newCommand().first.exitCode("new", "--author", "Class"))
    assertTrue(file("new/src/main/java/me/class_/new_/New.java").isFile)

    assertEquals(0, newCommand().first.exitCode("other", "--author", "42"))
    assertTrue(file("other/src/main/java/me/author/other/Other.java").isFile)
  }

  @Test
  fun `a failure while writing is reported and leaves nothing behind`() {
    val (cmd, t) =
        newCommand(
            scaffolder = ProjectScaffolder(installWrapper = { throw IOException("disk full") })
        )

    assertEquals(1, cmd.exitCode("doomed"))

    assertFalse(file("doomed").exists())
    assertTrue(t.writes.any { it.contains("Could not create") && it.contains("disk full") })
  }

  // ── Without one: the wizard ─────────────────────────────────────────

  @Test
  fun `accepting every default makes a Java plugin`() {
    val (cmd, t) = newCommand(keys = ENTER.repeat(6))

    assertEquals(0, cmd.exitCode())

    assertTrue(file("my-plugin/src/main/java/me/alex/myplugin/MyPlugin.java").isFile)
    assertEquals("paper@26.3#133", recipe("my-plugin").server.type)
    assertEquals(false, recipe("my-plugin").server.eula)
    assertTrue(t.writes.any { it.contains("My Plugin is ready") })
  }

  @Test
  fun `every answer is used`() {
    val keys =
        "Shop Two$ENTER" +
            "Sam$ENTER" +
            "com.acme.shop$ENTER" +
            "$DOWN$ENTER" +
            "$DOWN$ENTER" +
            "$DOWN$ENTER"

    assertEquals(0, newCommand(keys).first.exitCode())

    assertTrue(file("shop-two/src/main/kotlin/com/acme/shop/ShopTwo.kt").isFile)
    assertTrue("Sam" in file("shop-two/src/main/resources/plugin.yml").readText())
    assertEquals(true, recipe("shop-two").server.eula)
    assertEquals("paper@1.21.11#133", recipe("shop-two").server.type)
  }

  @Test
  fun `options answer their questions`() {
    val keys = ENTER.repeat(3)

    assertEquals(
        0,
        newCommand(keys)
            .first
            .exitCode("--name", "Given", "--paper", "1.21.4", "--kotlin", "--eula"),
    )

    assertEquals("paper@1.21.4#133", recipe("given").server.type)
    assertTrue(file("given/src/main/kotlin").isDirectory)
  }

  @Test
  fun `an unusable answer is asked for again`() {
    write("taken/file", "x")
    val keys =
        "taken$ENTER" +
            "free$ENTER" +
            ENTER +
            "Not A Package$ENTER" +
            "com.int.x$ENTER" +
            ENTER.repeat(4)
    val (cmd, t) = newCommand(keys)

    assertEquals(0, cmd.exitCode())

    assertTrue(file("free/src/main/java/me/alex/free/Free.java").isFile)
    t.assertEmittedInOrder("taken already exists", "Not a package name", "Not a package name")
  }

  @Test
  fun `cancelling writes nothing`() {
    val (cmd, t) = newCommand(keys = ENTER + CTRL_C)

    assertEquals(ExitCodes.CANCELLED, cmd.exitCode())

    assertEquals(emptyList<String>(), canonicalTempDir.list()!!.toList())
    t.assertViewClosed()
  }

  @Test
  fun `without a terminal nobody is asked, and nothing is made`() {
    val (cmd, t) = newCommand(isTty = false)

    assertEquals(14, cmd.exitCode("--eula"))

    t.assertEmittedInOrder("nobody is here to ask", "'propel dev new my-plugin'")
    assertEquals(emptyList<String>(), canonicalTempDir.list()!!.toList())
  }
}
