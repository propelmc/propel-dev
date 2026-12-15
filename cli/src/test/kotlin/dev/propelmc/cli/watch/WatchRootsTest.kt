package dev.propelmc.cli.watch

import dev.propelmc.cli.config.FileCopy
import dev.propelmc.cli.config.PropelToml
import dev.propelmc.cli.config.ServerSource
import dev.propelmc.cli.config.ServerSpec
import java.io.File
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class WatchRootsTest {

  private val project = File("/project")
  private val server = ServerSpec("paper", ServerSource.Managed("26.3"), eula = true)

  private fun roots(recipe: PropelToml?) =
      WatchRoots.of(project, recipe).map { it.relativeTo(project).invariantSeparatorsPath }

  @Test
  fun `the sources, the build and the recipe are always watched`() {
    val roots = roots(null)
    assertEquals("src", roots.first())
    for (path in listOf("build.gradle.kts", "gradle/libs.versions.toml", "propel.toml")) {
      assertTrue(path in roots, path)
    }
  }

  @Test
  fun `the files the recipe copies in are watched, each once`() {
    val recipe =
        PropelToml(
            server,
            files =
                listOf(
                    FileCopy("./server/config.yml", "plugins/A/config.yml"),
                    FileCopy("server/config.yml", "plugins/B/config.yml"),
                    FileCopy("server/data", "plugins/A/data"),
                ),
        )
    assertEquals(listOf("server/config.yml", "server/data"), roots(recipe) - roots(null).toSet())
  }

  @Test
  fun `a proxy's secret is watched`() {
    val proxy =
        ServerSpec("velocity", ServerSource.Managed("4.3.1"), forwardingSecretFile = "secret")
    assertEquals(listOf("secret"), roots(PropelToml(proxy)) - roots(null).toSet())
  }
}
