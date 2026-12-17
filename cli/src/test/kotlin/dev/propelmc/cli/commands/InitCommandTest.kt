package dev.propelmc.cli.commands

import dev.propelmc.cli.config.PropelTomlReader
import dev.propelmc.cli.testing.FakePropelHost
import dev.propelmc.cli.testing.RenderTestBase
import dev.propelmc.cli.testing.isLayerZero
import dev.propelmc.cli.testing.testWarmUp
import dev.propelmc.cli.ui.EXIT_CANCELLED
import dev.propelmc.cli.ui.RecordingTerminal
import dev.propelmc.cli.ui.assertEmittedInOrder
import dev.propelmc.cli.ui.assertViewClosed
import java.io.File
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class InitCommandTest : RenderTestBase() {

  private fun newCommand(
      keys: String = "",
      isTty: Boolean = true,
      host: FakePropelHost? = null,
  ): Pair<InitCommand, RecordingTerminal> {
    val (ui, terminal) = newUi(keys, isTty)
    val warmUp = testWarmUp(ui, home.toPath().resolve("cache"), propel = host?.let { it::client })
    return InitCommand(ui, newPrompts(terminal), warmUp) to terminal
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
  fun `the base server can be made right away`() {
    write("build.gradle.kts", ktsBuild)
    FakePropelHost().use { host ->
      val (cmd, t) = newCommand(isTty = false, host = host)
      assertEquals(0, cmd.exitCode("--eula", "--warm"))
      t.assertEmittedInOrder("Propel Dev is set up", "Base server ready")
      t.assertViewClosed()
      assertTrue(isLayerZero(host.recipes.single()))
      assertEquals("paper@1.21.4", PropelTomlReader.read(host.recipes.single()).server.type)
    }
  }

  @Test
  fun `only with an accepted EULA, by the recipe that is there or on the command line`() {
    write("build.gradle.kts", ktsBuild)
    FakePropelHost().use { host ->
      val (cmd, t) = newCommand(isTty = false, host = host)
      assertEquals(0, cmd.exitCode("--warm"))
      t.assertEmittedInOrder("is set up", "not warmed: the Minecraft EULA is not accepted")
      assertEquals(false, recipe().server.eula)
      assertEquals(emptyList<String>(), host.calls)

      assertEquals(0, newCommand(host = host).first.exitCode("--warm", "--eula"))
      assertEquals(1, host.recipes.size)
      val (again, hinted) = newCommand(host = host)
      assertEquals(0, again.exitCode("--warm"))
      hinted.assertEmittedInOrder("Once propel.toml says eula = true, 'propel dev warm'")
      assertEquals(false, recipe().server.eula, "a recipe that is there stays as it is")

      write("propel.toml", file("propel.toml").readText().replace("eula = false", "eula = true"))
      val (accepted, told) = newCommand(host = host)
      assertEquals(0, accepted.exitCode("--warm"))
      told.assertEmittedInOrder("Base server already warm")
    }
  }

  @Test
  fun `the project is set up also when nothing can be warmed`() {
    write("build.gradle.kts", ktsBuild)
    val (cmd, t) = newCommand()
    assertEquals(0, cmd.exitCode("--eula", "--warm"))
    t.assertEmittedInOrder("is set up", "not warmed: Propel is not set up", "propel dev warm")

    write("propel.toml", "[server]\ntype = \"folia@1.21.11\"\neula = true\n")
    FakePropelHost().use { host ->
      val (folia, told) = newCommand(host = host)
      assertEquals(0, folia.exitCode("--warm"))
      told.assertEmittedInOrder("is set up", "not warmed: folia cannot load a plugin late")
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
        t.assertEmittedInOrder("is set up", "not warmed: $reason")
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
    assertEquals(1, cmd.exitCode("--warm"))
    t.assertEmittedInOrder("propel.toml is not a file", "finish the steps")
  }

  @Test
  fun `a project that is not set up yet has nothing to warm`() {
    write("build.gradle.kts", "buildscript {\n}\n")
    FakePropelHost().use { host ->
      assertEquals(1, newCommand(host = host).first.exitCode("--eula", "--warm"))
      assertEquals(emptyList<String>(), host.calls)
    }
  }

  // ── What it adds ────────────────────────────────────────────────────

  @Test
  fun `a directory without a build is refused`() {
    val (cmd, t) = newCommand()
    assertEquals(1, cmd.exitCode("--eula"))
    assertTrue(t.writes.any { it.contains("No build.gradle.kts or build.gradle") })
    assertEquals(emptyList<String>(), canonicalTempDir.list()!!.toList())
    t.assertViewClosed()
  }

  @Test
  fun `a Kotlin build gets the plugin, a recipe for its Paper version and the ignore rule`() {
    write("build.gradle.kts", ktsBuild)
    val (cmd, t) = newCommand()

    assertEquals(0, cmd.exitCode("--eula"))

    assertTrue(
        file("build.gradle.kts")
            .readText()
            .startsWith("plugins {\n    id(\"dev.propelmc\") version \"dev\"\n    java\n}"),
        file("build.gradle.kts").readText(),
    )
    assertEquals("paper@1.21.4", recipe().server.type)
    assertEquals(true, recipe().server.eula)
    assertEquals("# Propel Dev\n.propel/\n", file(".gitignore").readText())
    assertFalse(file("settings.gradle.kts").exists(), "a released plugin needs no repository")
    t.assertEmittedInOrder(
        "Found build.gradle.kts",
        "Added the Gradle plugin to build.gradle.kts",
        "propel.toml (Paper 1.21.4)",
        "Added .propel/ to .gitignore",
        "Propel Dev is set up",
        "propel dev",
    )
  }

  @Test
  fun `a Groovy build gets Groovy syntax`() {
    write("build.gradle", "plugins {\n    id 'java'\n}\n")

    assertEquals(0, newCommand().first.exitCode("--eula"))

    assertTrue(
        file("build.gradle")
            .readText()
            .contains("    id 'dev.propelmc' version 'dev'\n    id 'java'")
    )
  }

  @Test
  fun `a one-line plugins block stays valid after insertion`() {
    write("build.gradle.kts", "plugins { java }\n")

    assertEquals(0, newCommand().first.exitCode("--eula"))

    assertEquals(
        "plugins {\n    id(\"dev.propelmc\") version \"dev\"\n java }\n",
        file("build.gradle.kts").readText(),
    )
  }

  @Test
  fun `an empty one-line plugins block stays valid after insertion`() {
    write("build.gradle.kts", "plugins {}\n")

    assertEquals(0, newCommand().first.exitCode("--eula"))

    assertEquals(
        "plugins {\n    id(\"dev.propelmc\") version \"dev\"\n}\n",
        file("build.gradle.kts").readText(),
    )
  }

  @Test
  fun `a build without a plugins block gets one`() {
    write("build.gradle.kts", "version = \"1\"\n")

    assertEquals(0, newCommand().first.exitCode("--eula"))

    assertEquals(
        "plugins {\n    id(\"dev.propelmc\") version \"dev\"\n}\n\nversion = \"1\"\n",
        file("build.gradle.kts").readText(),
    )
  }

  @Test
  fun `a build with only a buildscript block is left to the user`() {
    val build = "buildscript {\n}\napply plugin: 'java'\n"
    write("build.gradle", build)
    val (cmd, t) = newCommand()

    assertEquals(1, cmd.exitCode("--eula"), "a step is left over")

    assertEquals(build, file("build.gradle").readText())
    t.assertEmittedInOrder("Add this to a plugins { } block in build.gradle", "Almost there")
    assertTrue(file("propel.toml").isFile, "the other steps are done all the same")
  }

  @Test
  fun `running it again changes nothing`() {
    write("build.gradle.kts", ktsBuild)
    newCommand().first.exitCode("--eula")
    val before = canonicalTempDir.listFiles()!!.associate { it.name to it.readText() }
    val (cmd, t) = newCommand()

    assertEquals(0, cmd.exitCode())

    assertEquals(before, canonicalTempDir.listFiles()!!.associate { it.name to it.readText() })
    t.assertEmittedInOrder("already applied", "propel.toml already exists", "set up")
  }

  @Test
  fun `an existing recipe with a mistake is reported, never rewritten`() {
    write("build.gradle.kts", ktsBuild)
    val broken = write("propel.toml", "[server]\ntyp = \"paper@1.21.4\"\n")
    val (cmd, t) = newCommand()

    assertEquals(1, cmd.exitCode())

    assertEquals("[server]\ntyp = \"paper@1.21.4\"\n", broken.readText())
    t.assertEmittedInOrder("Propel would refuse it", "typ", "Almost there")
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
  fun `cancelling the question leaves the project as it was`() {
    write("build.gradle.kts", ktsBuild)
    val (cmd, t) = newCommand(keys = CTRL_C)

    assertEquals(EXIT_CANCELLED, cmd.exitCode())

    assertEquals(ktsBuild, file("build.gradle.kts").readText())
    assertEquals(listOf("build.gradle.kts"), canonicalTempDir.list()!!.toList())
    t.assertViewClosed()
  }

  @Test
  fun `an unknown Paper version falls back to the default, and says so`() {
    write("build.gradle.kts", "plugins {\n}\n")
    val (cmd, t) = newCommand()

    assertEquals(0, cmd.exitCode("--eula"))

    assertEquals("paper@1.21.11", recipe().server.type)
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

  // ── A Gradle plugin published to this machine ───────────────────────

  private fun publishLocally() {
    File(home, ".m2/repository/dev/propelmc/dev.propelmc.gradle.plugin/dev").mkdirs()
  }

  @Test
  fun `a locally published plugin is resolved from the local repository`() {
    publishLocally()
    write("build.gradle.kts", ktsBuild)
    write("settings.gradle.kts", "rootProject.name = \"x\"\n")

    assertEquals(0, newCommand().first.exitCode("--eula"))
    val settings = file("settings.gradle.kts").readText()
    assertTrue(settings.startsWith("pluginManagement {"), settings)
    assertTrue(settings.endsWith("rootProject.name = \"x\"\n"), settings)

    assertEquals(0, newCommand().first.exitCode())
    assertEquals(settings, file("settings.gradle.kts").readText(), "and only once")
  }

  @Test
  fun `a build without settings gets a settings file for it`() {
    publishLocally()
    write("build.gradle.kts", ktsBuild)

    assertEquals(0, newCommand().first.exitCode("--eula"))

    assertTrue(file("settings.gradle.kts").readText().contains("mavenLocal()"))
  }

  @Test
  fun `plugin management that is already there is left to the user`() {
    publishLocally()
    write("build.gradle.kts", ktsBuild)
    write("settings.gradle", "pluginManagement { repositories { gradlePluginPortal() } }\n")
    val (cmd, t) = newCommand()

    assertEquals(1, cmd.exitCode("--eula"))

    assertTrue(t.writes.any { it.contains("Add mavenLocal() to the pluginManagement") })
  }
}
