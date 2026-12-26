package dev.propelmc.cli.commands

import dev.propelmc.cli.session.SessionLock
import dev.propelmc.cli.testing.RenderTestBase
import dev.propelmc.cli.ui.RecordingTerminal
import dev.propelmc.cli.ui.assertEmittedInOrder
import dev.propelmc.cli.ui.assertViewClosed
import java.io.File
import java.nio.file.Files
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test

class CleanCommandTest : RenderTestBase() {

  private fun newCommand(isTty: Boolean = true): Pair<CleanCommand, RecordingTerminal> {
    val (ui, terminal) = newUi(isTty = isTty)
    return CleanCommand(ui, newPrompts(terminal), environmentOf()) to terminal
  }

  /** What is left, but for the lock that the command itself takes there. */
  private fun left(directory: String = ".propel"): List<String> =
      file(directory).list().orEmpty().filter { it != SessionLock.FILE }.sorted()

  private fun worldAndLogs() {
    write(".propel/dev-world/region/r.0.0.mca", "x".repeat(2048))
    write(".propel/seed-world.sha256", "abc")
    write(".propel/ops.json", "[]")
    write(".propel/logs/latest.log", "log")
    write("propel.toml", "committed")
  }

  @Test
  fun `a project without local state has nothing to clean`() {
    val (cmd, t) = newCommand()
    assertEquals(0, cmd.exitCode())
    assertTrue(t.writes.any { it.contains("Nothing to clean") })
    t.assertViewClosed()
  }

  @Test
  fun `what a killed session told of itself is not worth a word`() {
    write(".propel/session.json", "{}")
    val (cmd, t) = newCommand()
    assertEquals(0, cmd.exitCode("--all", "--yes"))
    assertTrue(t.writes.any { it.contains("Nothing to clean") })
  }

  @Test
  fun `neither is what each build or session makes again`() {
    write(".propel/build.log", "BUILD SUCCESSFUL")
    write(".propel/propel-dev.init.gradle", "script")
    write(".propel/session.log", "Ready")
    write(".propel/session.log.1", "Starting")
    write(".propel/session.1.log", "Ready")
    val (cmd, t) = newCommand()
    assertEquals(0, cmd.exitCode("--yes"))
    assertTrue(t.writes.any { it.contains("Nothing to clean") })
    assertFalse(t.writes.any { it.contains("Kept:") })

    assertEquals(0, newCommand().first.exitCode("--all", "--yes"))
    assertEquals(emptyList<String>(), left())
  }

  @Test
  fun `the default deletes the dev world and its seed digest, and says what it kept`() {
    worldAndLogs()
    val (cmd, t) = newCommand()

    assertEquals(0, cmd.exitCode("--yes"))

    assertEquals(listOf("logs", "ops.json"), left())
    assertTrue(file("propel.toml").isFile)
    t.assertEmittedInOrder(
        "This will delete:",
        "dev-world/  2.0 KiB",
        "seed-world.sha256  3 B",
        "Kept: logs/, ops.json. Use --all",
        "Deleted dev-world/",
        "Deleted seed-world.sha256",
        "Clean.",
    )
  }

  @Test
  fun `what a program that was killed has asked a session for is none of the user's`() {
    write(".propel/session.fresh-world.1", "")
    val (cmd, t) = newCommand()
    assertEquals(0, cmd.exitCode("--yes"))
    t.assertEmittedInOrder("Nothing to clean")
    assertFalse("fresh-world" in t.raw, t.raw)
  }

  @Test
  fun `the world of native mode is a dev world too`() {
    write(".propel/native/dev-world/world/level.dat", "level")
    write(".propel/native/seed-world.sha256", "abc")
    write(".propel/native/ops.json", "[]")
    write(".propel/eula", "accepted")
    val (cmd, t) = newCommand()

    assertEquals(0, cmd.exitCode("--yes"))

    assertEquals(listOf("eula", "native"), left())
    assertEquals(listOf("ops.json"), left(".propel/native"))
    t.assertEmittedInOrder(
        "Kept: eula, native/ops.json. Use --all",
        "Deleted native/dev-world/",
        "Deleted native/seed-world.sha256",
    )
  }

  @Test
  fun `--all takes the native mode's directory as a whole`() {
    write(".propel/native/dev-world/world/level.dat", "level")
    write(".propel/native/ops.json", "[]")
    val (cmd, t) = newCommand()

    assertEquals(0, cmd.exitCode("--all", "--yes"))

    assertEquals(emptyList<String>(), left())
    t.assertEmittedInOrder("Deleted native/")
  }

  @Test
  fun `nothing is deleted while a session runs, which would write its world back`() {
    worldAndLogs()
    SessionLock.take(canonicalTempDir)!!.use {
      val (cmd, t) = newCommand()
      assertEquals(13, cmd.exitCode("--all", "--yes"))
      t.assertEmittedInOrder("A 'propel dev' is running in this project", "reload --fresh-world")
      t.assertViewClosed()
    }
    assertTrue(file(".propel/dev-world/region/r.0.0.mca").isFile)

    assertEquals(0, newCommand().first.exitCode("--yes"))
    assertFalse(file(".propel/dev-world").exists())
  }

  @Test
  fun `without a way to tell whether a session runs, nothing is deleted`() {
    worldAndLogs()
    file(".propel/${SessionLock.FILE}").mkdirs() // So it cannot be opened.
    val (cmd, t) = newCommand()
    assertEquals(1, cmd.exitCode("--yes"))
    t.assertEmittedInOrder("Cannot write to .propel: ")
    assertTrue(file(".propel/dev-world/region/r.0.0.mca").isFile)
  }

  @Test
  fun `--all deletes everything below the state directory and nothing beside it`() {
    worldAndLogs()
    val (cmd, t) = newCommand()

    assertEquals(0, cmd.exitCode("--all", "-y"))

    assertEquals(emptyList<String>(), left())
    assertTrue(file("propel.toml").isFile)
    assertFalse(t.writes.any { it.contains("Kept:") })
  }

  @Test
  fun `with only other state, the default deletes nothing and points at --all`() {
    write(".propel/ops.json", "[]")
    val (cmd, t) = newCommand()

    assertEquals(0, cmd.exitCode())

    assertTrue(file(".propel/ops.json").isFile)
    t.assertEmittedInOrder("Nothing to clean", "Kept: ops.json. Use --all")
  }

  @Test
  fun `yes deletes and no keeps`() {
    worldAndLogs()
    stubStdin("n\n")
    val (declined, t) = newCommand()
    assertEquals(ExitCodes.CANCELLED, declined.exitCode())
    assertTrue(file(".propel/dev-world").isDirectory)
    assertTrue(t.writes.any { it.contains("Cancelled") })

    stubStdin("y\n")
    assertEquals(0, newCommand().first.exitCode())
    assertFalse(file(".propel/dev-world").exists())
  }

  @Test
  fun `without a terminal nobody is asked, and nothing is deleted`() {
    worldAndLogs()
    stubStdin("y\n")
    val (cmd, t) = newCommand(isTty = false)
    assertEquals(14, cmd.exitCode())
    t.assertEmittedInOrder("This will delete:", "Nobody is here", "Add --yes")
    assertFalse(t.raw.contains("Are you sure?"))
    assertTrue(file(".propel/dev-world").isDirectory)

    assertEquals(0, newCommand(isTty = false).first.exitCode("--yes"))
    assertFalse(file(".propel/dev-world").exists())
  }

  @Test
  fun `a linked world is unlinked, and what it links to survives`() {
    val shared = File(home, "shared-world").apply { mkdirs() }
    File(shared, "level.dat").writeText("precious")
    file(".propel").mkdirs()
    Files.createSymbolicLink(file(".propel/dev-world").toPath(), shared.toPath())

    assertEquals(0, newCommand().first.exitCode("--yes"))

    assertEquals(emptyList<String>(), left())
    assertEquals("precious", File(shared, "level.dat").readText())
  }

  @Test
  fun `what cannot be deleted is named and fails the command`() {
    val world = write(".propel/dev-world/level.dat", "x").parentFile
    assumeTrue(
        world.setWritable(false) &&
            !File(world, "probe").runCatching { createNewFile() }.getOrDefault(false)
    )
    try {
      val (cmd, t) = newCommand()
      assertEquals(1, cmd.exitCode("--yes"))
      assertTrue(t.writes.any { it.contains("Could not delete dev-world/") })
      assertFalse(t.writes.any { it.contains("Clean.") })
    } finally {
      world.setWritable(true)
    }
  }
}
