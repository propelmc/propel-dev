package dev.propelmc.cli.session

import dev.propelmc.cli.config.PropelToml
import dev.propelmc.cli.config.PropelTomlReader
import dev.propelmc.cli.gradle.ProjectMetadata
import dev.propelmc.cli.testing.SessionTestBase
import dev.propelmc.cli.ui.RecordingTerminal
import dev.propelmc.cli.ui.TerminalUI
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** What a session says of a build that worked. */
internal class BuildNoticesTest : SessionTestBase() {

  private fun paper(version: String): PropelToml =
      PropelTomlReader.read("[server]\ntype = \"paper@$version\"\neula = true\n")

  /** What is said of [builds], one after the other. */
  private fun said(recipe: PropelToml?, vararg builds: ProjectMetadata): List<String> {
    val terminal = RecordingTerminal()
    val notices = BuildNotices(TerminalUI(terminal), ProjectRecipe(project, recipe))
    builds.forEach(notices::about)
    return terminal.writes.map { it.trim() }
  }

  @Test
  fun `without any version it is 1_21_11 as ever, and it says how to get another`() {
    val silent = shop.copy(paperVersion = "")
    val said = said(recipe = null, silent, silent)
    assertEquals(3, said.size, "$said")
    assertTrue("so the server is 1.21.11" in said[0], said[0])
    assertTrue("'propel dev init'" in said[1] && "type = \"paper@26.3\"" in said[1], said[1])
    assertTrue("converts the dev world for good" in said[2], said[2])
    val recipe = ProjectRecipe(project, null).effective(silent)
    assertEquals("paper@1.21.11", recipe.server.type, "a newer one would convert its dev world")
    assertEquals(emptyList<String>(), said(recipe = null, shop))
    assertEquals(emptyList<String>(), said(paper("1.21.4"), silent))
  }

  @Test
  fun `a library that Gradle did not find is named, and again if it goes missing again`() {
    val without = shop.copy(missingLibraries = listOf("no.such:thing:1", "nor:this:2"))
    val line = "⚠  Gradle did not find no.such:thing:1, nor:this:2. The server goes without"
    assertEquals(listOf(line), said(paper("1.21.4"), without, without))
    assertEquals(listOf(line, line), said(paper("1.21.4"), without, shop, without))
  }

  @Test
  fun `a plugin that paperweight gives Spigot's names hears where that makes a difference`() {
    val withNames = shop.copy(hasReobfJar = true)
    for (old in listOf("1.19.4", "1.20", "1.20.4")) {
      assertTrue("does not work on paper@$old" in said(paper(old), withNames)[0], old)
      assertEquals(emptyList<String>(), said(paper(old), shop), old)
    }
    for (new in listOf("1.20.5", "1.21", "26.3")) {
      assertEquals(emptyList<String>(), said(paper(new), withNames), new)
    }
  }

  @Test
  fun `a session says it as soon as it has built`() {
    gradle.nextMetadataFast = shop.copy(missingLibraries = listOf("no.such:thing:1"))
    beginAndWatch()
    assertSaid("Gradle did not find no.such:thing:1. The server goes without")
  }
}
