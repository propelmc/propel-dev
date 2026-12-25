package dev.propelmc.cli.commands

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
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class InitCommandTest : RenderTestBase() {

  private fun newCommand(
      keys: String = "",
      isTty: Boolean = true,
      host: FakePropelHost? = null,
      newestBuild: () -> Long = { NEWEST_BUILD },
  ): Pair<InitCommand, RecordingTerminal> {
    val (ui, terminal) = newUi(keys, isTty)
    val warmUp = testWarmUp(ui, home.toPath().resolve("cache"), propel = host?.let { it::client })
    val prompts = newPrompts(terminal)
    return InitCommand(ui, prompts, environmentOf(), testServices(warmUp, newestBuild)) to terminal
  }

  private val ktsBuild =
      """
      plugins {
          java
      }
      dependencies {
          compileOnly("io.papermc.paper:paper-api:1.21.4-R0.1-SNAPSHOT")
      }
      """
          .trimIndent()

  private fun recipe() = PropelTomlReader.readProject(canonicalTempDir)!!

  // ── With --warm ─────────────────────────────────────────────────────

  @Test
  fun `the snapshot can be made right away`() {
    write("build.gradle.kts", ktsBuild)
    FakePropelHost().use { host ->
      val (cmd, t) = newCommand(isTty = false, host = host)
      assertEquals(0, cmd.exitCode("--eula", "--warm"))
      t.assertEmittedInOrder("Propel Dev is set up", "Snapshot ready")
      t.assertViewClosed()
      assertTrue(isLayerZero(host.recipes.single()))
      assertEquals("paper@1.21.4#133", PropelTomlReader.read(host.recipes.single()).server.type)
    }
  }

  @Test
  fun `only with an accepted EULA, by the recipe that is there or on the command line`() {
    write("build.gradle.kts", ktsBuild)
    FakePropelHost().use { host ->
      val (cmd, t) = newCommand(isTty = false, host = host)
      assertEquals(0, cmd.exitCode("--warm"))
      t.assertEmittedInOrder("is set up", "No snapshot was made: The Minecraft EULA isn't accepted")
      assertEquals(false, recipe().server.eula)
      assertEquals(emptyList<String>(), host.calls)

      assertEquals(0, newCommand(host = host).first.exitCode("--warm", "--eula"))
      assertEquals(1, host.recipes.size)
      val (again, hinted) = newCommand(host = host)
      assertEquals(0, again.exitCode("--warm"))
      hinted.assertEmittedInOrder("Accept it (https://aka.ms/MinecraftEULA) with --eula, or with")
      assertEquals(false, recipe().server.eula, "a recipe that is there stays as it is")

      write("propel.toml", file("propel.toml").readText().replace("eula = false", "eula = true"))
      val (accepted, told) = newCommand(host = host)
      assertEquals(0, accepted.exitCode("--warm"))
      told.assertEmittedInOrder("The snapshot is there already")
    }
  }

  @Test
  fun `the project is set up also when nothing can be warmed`() {
    write("build.gradle.kts", ktsBuild)
    val (cmd, t) = newCommand()
    assertEquals(0, cmd.exitCode("--eula", "--warm"))
    t.assertEmittedInOrder(
        "is set up",
        "No snapshot was made: Propel is not set up",
        "propel dev warm",
    )

    write("propel.toml", "[server]\ntype = \"folia@1.21.11\"\neula = true\n")
    FakePropelHost().use { host ->
      val (folia, told) = newCommand(host = host)
      assertEquals(0, folia.exitCode("--warm"))
      told.assertEmittedInOrder(
          "is set up",
          "No snapshot was made: folia cannot load a plugin late",
      )
      assertFalse(told.writes.any { "propel dev warm" in it }, "it would not help")
      assertEquals(emptyList<String>(), host.calls)
    }
  }

  @Test
  fun `what is wrong in the project is told, without advice that would not help`() {
    write("build.gradle.kts", ktsBuild)
    val server = "[server]\ntype = \"paper@26.3\"\neula = true\n"
    FakePropelHost().use { host ->
      fun assertNotWarmed(reason: String) {
        val (cmd, t) = newCommand(host = host)
        assertEquals(0, cmd.exitCode("--warm"), "it is set up all the same")
        t.assertEmittedInOrder("is set up", "No snapshot was made: $reason")
        assertFalse(t.writes.any { "propel dev warm" in it }, reason)
        assertEquals(emptyList<String>(), host.calls)
      }
      write("propel.toml", "$server[network]\nports = [7173]\n")
      assertNotWarmed("propel.toml has a problem")
      write("propel.toml", "$server[[files]]\nsrc = \"ops.json\"\ndest = \"ops.json\"\n")
      assertNotWarmed("files.src: \"ops.json\" does not exist")
      write("propel.toml", server)
      file("propel.lock").writeBytes(byteArrayOf(-1, -2))
      assertNotWarmed("propel.lock cannot be read")
    }
  }

  @Test
  fun `a propel toml that is no file is left for the user`() {
    write("build.gradle.kts", ktsBuild)
    file("propel.toml").mkdir()
    val (cmd, t) = newCommand()
    assertEquals(14, cmd.exitCode("--warm"))
    t.assertEmittedInOrder("propel.toml is not a file")
  }

  @Test
  fun `a project that is not set up yet has nothing to warm`() {
    write("build.gradle.kts", ktsBuild)
    write("propel.toml", "")
    FakePropelHost().use { host ->
      assertEquals(14, newCommand(host = host).first.exitCode("--eula", "--warm"))
      assertEquals(emptyList<String>(), host.calls)
    }
  }

  // ── What it adds ────────────────────────────────────────────────────

  @Test
  fun `a directory without a build is refused`() {
    val (cmd, t) = newCommand()
    assertEquals(14, cmd.exitCode("--eula"))
    t.assertEmittedInOrder("There is no Gradle project in this directory", "propel dev new")
    assertEquals(emptyList<String>(), canonicalTempDir.list()!!.toList())
    t.assertViewClosed()
  }

  @Test
  fun `a project gets a recipe for its Paper version and the ignore rule, and keeps its build`() {
    write("build.gradle.kts", ktsBuild)
    write("src/main/resources/plugin.yml", "name: Shop")
    val (cmd, t) = newCommand()

    assertEquals(0, cmd.exitCode("--eula"))

    assertEquals(ktsBuild, file("build.gradle.kts").readText())
    assertEquals("paper@1.21.4#133", recipe().server.type)
    assertEquals(true, recipe().server.eula)
    assertEquals("# Propel Dev\n.propel/\n", file(".gitignore").readText())
    assertFalse(file("settings.gradle.kts").exists(), "it would cut a subproject off")
    assertFalse(t.writes.any { "plugin.yml" in it }, "${t.writes}")
    t.assertEmittedInOrder(
        "propel.toml (paper@1.21.4#133)",
        "Added .propel/ to .gitignore",
        "Propel Dev is set up",
        "propel dev",
    )
  }

  @Test
  fun `where there is no plugin, it names the project that has one, and writes nothing`() {
    write("settings.gradle.kts", "include(\"paper\")")
    write("paper/src/main/resources/plugin.yml", "name: Shop")
    val (cmd, t) = newCommand()

    assertEquals(14, cmd.exitCode("--eula"))

    t.assertEmittedInOrder(
        "There is no plugin in this project",
        "There is one in paper",
        "'cd paper'",
    )
    assertFalse(file("propel.toml").exists())
  }

  @Test
  fun `a version that PaperMC does not have writes nothing`() {
    write("build.gradle.kts", ktsBuild)
    val none = NoPaperException("PaperMC has no Paper 1.21.4", wayOut = null)
    val (cmd, t) = newCommand(newestBuild = { throw none })

    assertEquals(14, cmd.exitCode("--eula"))

    t.assertEmittedInOrder("PaperMC has no Paper 1.21.4")
    assertEquals(listOf("build.gradle.kts"), canonicalTempDir.list()!!.toList())
  }

  @Test
  fun `a project with sources may have a plugin whose descriptor the build makes`() {
    write("build.gradle.kts", ktsBuild)
    write("src/main/java/Shop.java", "")
    write("addon/src/main/resources/plugin.yml", "name: Addon")
    val (cmd, t) = newCommand()
    assertEquals(0, cmd.exitCode("--eula"))
    t.assertEmittedInOrder("is set up", "There is no src/main/resources/plugin.yml yet")
  }

  @Test
  fun `a project without a descriptor is set up, and hears of it`() {
    write("build.gradle.kts", ktsBuild)
    val (cmd, t) = newCommand()

    assertEquals(0, cmd.exitCode("--eula"))

    t.assertEmittedInOrder("is set up", "no src/main/resources/plugin.yml yet")
  }

  @Test
  fun `running it again changes nothing`() {
    write("build.gradle.kts", ktsBuild)
    newCommand().first.exitCode("--eula")
    val before = canonicalTempDir.listFiles()!!.associate { it.name to it.readText() }
    val (cmd, t) = newCommand()

    assertEquals(0, cmd.exitCode())

    assertEquals(before, canonicalTempDir.listFiles()!!.associate { it.name to it.readText() })
    t.assertEmittedInOrder("propel.toml already exists", "set up")
  }

  @Test
  fun `an existing recipe with a mistake is reported, never rewritten`() {
    write("build.gradle.kts", ktsBuild)
    val broken = write("propel.toml", "[server]\ntyp = \"paper@1.21.4\"\n")
    val (cmd, t) = newCommand()

    assertEquals(14, cmd.exitCode())

    assertEquals("[server]\ntyp = \"paper@1.21.4\"\n", broken.readText())
    t.assertEmittedInOrder("propel.toml has problems", "typ")
  }

  @Test
  fun `the EULA is accepted only by saying so`() {
    write("build.gradle.kts", ktsBuild)
    val (notNow, t) = newCommand(keys = ENTER)
    assertEquals(0, notNow.exitCode())
    assertEquals(false, recipe().server.eula)
    t.assertEmittedInOrder("set up", "accept the Minecraft EULA", "eula = true")

    file("propel.toml").delete()
    assertEquals(0, newCommand(keys = DOWN + ENTER).first.exitCode())
    assertEquals(true, recipe().server.eula)
  }

  @Test
  fun `without a terminal nobody is asked, and the recipe says no`() {
    write("build.gradle.kts", ktsBuild)
    val (cmd, t) = newCommand(isTty = false)
    assertEquals(0, cmd.exitCode())
    assertEquals(false, recipe().server.eula)
    assertFalse(t.raw.contains("Do you accept"))
    t.assertEmittedInOrder("set up", "accept the Minecraft EULA")
  }

  @Test
  fun `cancelling the question leaves the project as it was`() {
    write("build.gradle.kts", ktsBuild)
    val (cmd, t) = newCommand(keys = CTRL_C)

    assertEquals(ExitCodes.CANCELLED, cmd.exitCode())

    assertEquals(ktsBuild, file("build.gradle.kts").readText())
    assertEquals(listOf("build.gradle.kts"), canonicalTempDir.list()!!.toList())
    t.assertViewClosed()
  }

  @Test
  fun `a project that names no Paper version stays on 1_21_11, and hears so`() {
    write("build.gradle.kts", "plugins {\n}\n")
    val (cmd, t) = newCommand()

    assertEquals(0, cmd.exitCode("--eula"))

    assertEquals("paper@1.21.11#133", recipe().server.type)
    assertTrue(t.writes.any { it.contains("No Paper version found") })
  }

  @Test
  fun `the ignore rule is added once, after what is there`() {
    write("build.gradle.kts", ktsBuild)
    write(".gitignore", "build/")
    newCommand().first.exitCode("--eula")
    assertEquals("build/\n\n# Propel Dev\n.propel/\n", file(".gitignore").readText())

    write(".gitignore", "build/\n/.propel\n")
    newCommand().first.exitCode("--eula")
    assertEquals("build/\n/.propel\n", file(".gitignore").readText())
  }
}
