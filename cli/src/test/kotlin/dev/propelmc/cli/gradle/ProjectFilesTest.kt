package dev.propelmc.cli.gradle

import dev.propelmc.cli.testing.RenderTestBase
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ProjectFilesTest : RenderTestBase() {

  @Test
  fun `a project has a script here, of any name, or is below the settings of one`() {
    write("no/src/main/resources/plugin.yml", "")
    assertFalse(ProjectFiles.isGradleProject(file("no")))

    for (script in listOf("build.gradle", "build.gradle.kts", "paper.gradle.kts")) {
      write("a-$script/$script", "")
      assertTrue(ProjectFiles.isGradleProject(file("a-$script")), script)
    }
    write("all/settings.gradle", "")
    write("all/plugins/shop/src/Main.java", "")
    assertTrue(ProjectFiles.isGradleProject(file("all/plugins/shop")))
  }

  @Test
  fun `the plugins below are named, but none in what a build has made`() {
    for (path in
        listOf("paper", "extras/boats", "build/copy", ".gradle/x", "src/it", "1/2/3/4/5")) {
      write("$path/src/main/resources/plugin.yml", "")
    }
    write("folia/src/main/resources/paper-plugin.yml", "")
    write("velocity/src/main/resources/velocity-plugin.json", "")

    val names = ProjectFiles.pluginsBelow(canonicalTempDir).map { it.relativeTo(canonicalTempDir) }

    assertEquals(listOf("extras/boats", "folia", "paper"), names.map { it.invariantSeparatorsPath })
    assertTrue(ProjectFiles.wayOut(canonicalTempDir).last().contains("'cd paper'"))
    assertTrue(ProjectFiles.wayOut(file("velocity")).last().contains("propel dev new"))
  }
}
