package dev.propelmc.cli.session

import dev.propelmc.cli.config.RequestedMode
import dev.propelmc.cli.testing.SessionTestBase
import dev.propelmc.cli.testing.writeJar
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/**
 * A project with a sibling, whose jar goes to the server beside the plugin: a build makes it anew
 * whenever its source has changed.
 */
internal class SiblingProjectsTest : SessionTestBase() {

  @BeforeEach
  fun addSibling() {
    write("propel.toml", "plugins = [\"$JAR\"]\n$RECIPE")
    write(SOURCE, "1")
    var built: String? = null
    val began = System.currentTimeMillis()
    gradle.duringBuild = {
      val source = file(SOURCE).readText()
      if (source != built) {
        writeJar(file(JAR), "plugin.yml" to "name: Boats\n", "Boats.class" to source)
        built = source
      }
      if (gradle.siblings.isEmpty()) gradle.joinedBy(file("boats"), began + 1)
    }
    file(SOURCE).setLastModified(began)
  }

  private fun saveBoats(text: String) = write(SOURCE, text)

  /** The watcher looks several times meanwhile. */
  private fun assertNoOtherRound(builds: Int) {
    Thread.sleep(QUIET_MS)
    assertEquals(builds, gradle.calls.count { it == "metadataFast" }, screen.raw)
  }

  @Test
  fun `neither the sibling nor its jar, which the first build made, is a change`() {
    beginAndWatch(layered = false)
    assertNoOtherRound(builds = 1)
    assertNotSaid("Change detected")
    assertNotSaid("Also new")
    assertEquals(1, host.recipes.size)
  }

  @Test
  fun `a save in the sibling takes its jar to the server in the same round`() {
    beginAndWatch(layered = false)
    val events = eventsOf { saveBoats("another") }
    assertTrue("built snp_2" in events, events.toString())
    assertEquals("snp_2", host.live!!.snapshot)
    assertSaid("Change detected: $SOURCE")
    assertSaid("Also new for the server: $JAR")
    assertNoOtherRound(builds = 2)
  }

  @Test
  fun `so does one while the world starts over`() {
    beginAndWatch(layered = false)
    gradle.duringBuild = { writeJar(file(JAR), "plugin.yml" to "name: Boats\nversion: 2\n") }
    assertTrue("built snp_2" in eventsOf { press('r') })
    assertNoOtherRound(builds = 2)
  }

  @Test
  fun `a jar that the build leaves alone is no reason for another server`() {
    beginAndWatch(layered = false)
    assertTrue("instantSwap" in eventsOf { save(body = 2) })
    assertEquals("snp_1", host.live!!.snapshot)
    assertNoOtherRound(builds = 2)
  }

  @Test
  fun `a build that fails after the jar was made fails once, and the next one brings it`() {
    beginAndWatch(layered = false)
    gradle.compiles = false
    val events = eventsOf(WAITING) { saveBoats("another") }
    assertFalse(events.any { "built" in it }, events.toString())
    assertNoOtherRound(builds = 2)
    gradle.compiles = true
    assertTrue("built snp_2" in eventsOf { save(body = 2) })
    assertNoOtherRound(builds = 3)
  }

  @Test
  fun `a jar that is made with the plugin's own goes to the same server`() {
    write("build/libs/shop-1.0.jar", "the plugin's own")
    beginAndWatch(RequestedMode.NATIVE, layered = false)
    gradle.duringPackaging = { writeJar(file(JAR), "plugin.yml" to "name: Boats\nversion: 2\n") }
    round(WATCHING) { save(1, "added") }
    assertNoOtherRound(builds = 2)
  }

  @Test
  fun `the scripts of the sibling are the build's too`() {
    beginAndWatch(layered = false)
    gradle.calls.clear()
    round(WATCHING) { write("boats/build.gradle.kts", "// another library") }
    assertEquals(listOf("close", "metadataFast"), gradle.calls.toList())
  }

  private companion object {
    const val SOURCE = "boats/src/main/java/Boats.java"
    const val JAR = "build/plugins/Boats.jar"
    const val QUIET_MS = 600L
  }
}
