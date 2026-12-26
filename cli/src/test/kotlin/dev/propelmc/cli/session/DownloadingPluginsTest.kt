package dev.propelmc.cli.session

import dev.propelmc.cli.testing.FakePropelHost.Problem
import dev.propelmc.cli.testing.SessionTestBase
import dev.propelmc.cli.testing.writeJar
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/**
 * Sessions whose plugin builds on `Perms`, which has downloaded what it needs in layer 0, and on
 * `Carts`, which has not been in any server yet.
 */
internal class DownloadingPluginsTest : SessionTestBase() {

  @BeforeEach
  fun setUpPlugins() {
    val files =
        listOf("Perms", "Carts").joinToString("") {
          "[[files]]\nsrc = \"dev/$it.yml\"\ndest = \"plugins/$it/config.yml\"\n"
        }
    write("propel.toml", "plugins = [\"libs/Perms.jar\", \"libs/Carts.jar\"]\n$RECIPE$files")
    val library = "a/Libraries.class" to "https://repo1.maven.org/maven2/"
    writeJar(file("libs/Perms.jar"), "plugin.yml" to "name: Perms", library)
    writeJar(file("libs/Carts.jar"), "plugin.yml" to "name: Carts")
    write("dev/Perms.yml", "perms: 1")
    write("dev/Carts.yml", "carts: 1")
    gradle.nextMetadataFast = shop.copy(depend = listOf("Perms", "Carts"))
  }

  private fun config(of: String) = serverHas()["plugins/$of/config.yml"]

  @Test
  fun `a file of the recipe does not come to take the place of all that one has there`() {
    beginAndWatch()
    assertTrue("plugins/Perms/config.yml" in host.recipes.single(), "the server has it")
    assertEquals(listOf("default", "carts: 1"), listOf(config("Perms"), config("Carts")))

    round(WATCHING) { save(1, "added") }

    serverWith("plugins/Perms/data.db", "admins")
    round(WATCHING) { save(1, "added") }
    assertEquals("admins", serverHas()["plugins/Perms/data.db"])
    assertEquals("perms: 1", config("Perms"), "what is kept lacks it")
  }

  @Test
  fun `nor does it in a session that finds the snapshot`() {
    beginAndWatch(freshWorld = true).stop()
    val builds = host.recipes.size
    beginAndWatch(freshWorld = true)
    assertEquals(builds, host.recipes.size)
    assertEquals(listOf("default", "carts: 1"), listOf(config("Perms"), config("Carts")))
  }

  @Test
  fun `with -v, Propel's own words follow the reason for a server as a whole`() {
    host.buildProblem = { recipe ->
      Problem("boot_failed", "the server exited with 1").takeIf { "downloading.json" in recipe }
    }
    beginAndWatch()
    assertSaid("Built as a whole: the server in which Perms can download failed")
    assertFalse("Propel said" in screen.raw, "it has them already")
    running().stop()

    val log = """{"log_tail":["$DID_NOT_RUN: Perms"]}"""
    host.buildProblem = { recipe ->
      Problem("boot_failed", "the server exited with 1", log).takeIf {
        "downloading.json" in recipe
      }
    }
    beginAndWatch().stop()
    assertSaid("Built as a whole: Perms did not run in the server that is there to download in")
    assertFalse("Propel said" in screen.raw)
    ui.verbose = true
    beginAndWatch()
    assertSaid("Propel said: the server exited with 1")
  }

  private companion object {
    const val DID_NOT_RUN = "Nobody can start from this server, as this plugin did not run in it"
  }
}
