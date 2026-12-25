package dev.propelmc.cli.session

import dev.propelmc.cli.config.RequestedMode
import dev.propelmc.cli.gradle.MetadataResult
import dev.propelmc.cli.propel.Blob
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

  /** That the last snapshot was built with [jar] as it is now. */
  private fun assertBuiltWith(jar: String) =
      assertTrue(Blob.of(file(jar).toPath()).sha256 in host.inputs.last(), host.inputs.last())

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
    assertBuiltWith(JAR)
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

  /** Such as the jar of another plugin, which this one is compiled against as well. */
  @Test
  fun `a library that is saved while Gradle runs is built with, and is on the server`() {
    write("propel.toml", "plugins = [\"$LIBRARY\"]\n$RECIPE")
    writeJar(file(LIBRARY), "plugin.yml" to "name: Economy\n")
    beginAndWatch(layered = false)
    for ((compiles, version) in listOf(true to 2, false to 3)) {
      gradle.calls.clear()
      gradle.duringBuild = {
        if (gradle.calls.size == 1) {
          writeJar(file(LIBRARY), "plugin.yml" to "name: Economy\nversion: $version\n")
          gradle.compiles = compiles
        } else gradle.compiles = true
      }
      round(WATCHING) { save(body = version) }
      assertSaid("$LIBRARY changed meanwhile, so Gradle runs again")
      assertBuiltWith(LIBRARY)
      assertNoOtherRound(builds = 2)
    }
  }

  @Test
  fun `a task that writes a plugin outside the build directory, whenever it runs, ends the round`() {
    write("propel.toml", "plugins = [\"$LIBRARY\"]\n$RECIPE")
    var runs = 0
    gradle.duringBuild = {
      writeJar(file(LIBRARY), "plugin.yml" to "name: Boats\nversion: ${++runs}\n")
    }
    beginAndWatch(layered = false)
    assertNoOtherRound(builds = 2)
    round(WATCHING) { save(body = 2) }
    assertNoOtherRound(builds = 4)
    assertBuiltWith(LIBRARY)
  }

  @Test
  fun `a jar that a build renames is one round`() {
    write("propel.toml", "plugins = [\"build/plugins\"]\n$RECIPE")
    beginAndWatch(layered = false)
    gradle.duringBuild = {
      file(JAR).delete()
      writeJar(file("build/plugins/Boats-2.jar"), "plugin.yml" to "name: Boats\nversion: 2\n")
    }
    round(WATCHING) { save(body = 2) }
    assertNoOtherRound(builds = 2)
  }

  @Test
  fun `what the packaging made before it failed goes along with the next build`() {
    write("build/libs/shop-1.0.jar", "the plugin's own")
    beginAndWatch(RequestedMode.NATIVE, layered = false)
    gradle.duringPackaging = { writeJar(file(JAR), "plugin.yml" to "name: Boats\nversion: 2\n") }
    gradle.nextMetadataResult = MetadataResult.TaskFailed()
    round(WAITING) { save(1, "added") }
    assertNoOtherRound(builds = 2)
    gradle.duringPackaging = {}
    gradle.nextMetadataResult = null
    round(WATCHING) { save(1, "added", "more") }
    assertBuiltWith(JAR)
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
    const val LIBRARY = "libs/economy.jar"
    const val QUIET_MS = 600L
  }
}
