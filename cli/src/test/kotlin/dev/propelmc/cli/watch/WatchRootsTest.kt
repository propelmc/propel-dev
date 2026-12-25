package dev.propelmc.cli.watch

import dev.propelmc.cli.config.FileCopy
import dev.propelmc.cli.config.PluginSource
import dev.propelmc.cli.config.PropelToml
import dev.propelmc.cli.config.ServerSource
import dev.propelmc.cli.config.ServerSpec
import dev.propelmc.cli.gradle.LocalLibraries
import dev.propelmc.cli.gradle.SiblingProject
import java.io.File
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class WatchRootsTest {

  private val project = File("/project")
  private val server = ServerSpec("paper", ServerSource.Managed("26.3"), eula = true)

  private fun roots(recipe: PropelToml?) =
      WatchRoots.of(project, recipe).map { it.file.relativeTo(project).invariantSeparatorsPath }

  @Test
  fun `the sources, the build and the recipe are always watched`() {
    val roots = roots(null)
    assertEquals("src", roots.first())
    for (path in listOf("build.gradle.kts", "gradle/libs.versions.toml", "propel.toml")) {
      assertTrue(path in roots, path)
    }
  }

  @Test
  fun `so are the sources and the build of each sibling, which are known when they join`() {
    val api = SiblingProject(File("/api"), builtSince = 7)
    val nested = SiblingProject(File(project, "boats"), builtSince = 9)
    val roots = WatchRoots.of(project, null, listOf(api, nested))
    assertEquals(roots.size, roots.distinctBy { it.file }.size)
    assertTrue(WatchRoot(File(project, "src")) in roots)
    for (path in listOf("src", "build.gradle.kts", "gradle/libs.versions.toml")) {
      assertTrue(WatchRoot(File(api.dir, path), 7) in roots, path)
      assertTrue(WatchRoot(File(nested.dir, path), 9) in roots, path)
    }
    assertTrue(roots.none { it.file == File(api.dir, "propel.toml") })
  }

  @Test
  fun `of a project that builds nothing, only the scripts are`() {
    val root = SiblingProject(File("/all"), builtSince = 7, onlyScripts = true)
    val files = WatchRoots.of(project, null, listOf(root)).map { it.file }
    assertTrue(File(root.dir, "build.gradle.kts") in files)
    assertTrue(File(root.dir, "src") !in files)
  }

  @Test
  fun `where the build takes jars from the project, those are`() {
    val libs = LocalLibraries(File(project, "libs"), builtSince = 7)
    val roots = WatchRoots.of(project, null, libraries = listOf(libs))
    assertEquals(WatchRoot(libs.dir, 7, onlyJars = true), roots.last())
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
  fun `the jars are watched, and those in a directory by name`(@TempDir directory: File) {
    for (path in listOf("plugins/A.jar", "plugins/B.jar", "plugins/notes.txt")) {
      File(directory, path).apply { parentFile.mkdirs() }.writeText("x")
    }
    val recipe =
        PropelToml(
            server.copy(source = ServerSource.Jar("server/paper.jar")),
            plugins =
                listOf(
                    PluginSource.Path("plugins"),
                    PluginSource.Path("libs/C.jar"),
                    PluginSource.Modrinth("luckperms", "5.5.71"),
                ),
        )
    assertEquals(
        setOf(
            "propel.toml",
            "propel.lock",
            "plugins/A.jar",
            "plugins/B.jar",
            "libs/C.jar",
            "server/paper.jar",
        ),
        WatchRoots.ofServer(directory, recipe)
            .map { it.relativeTo(directory).invariantSeparatorsPath }
            .toSet(),
    )
  }

  @Test
  fun `a proxy's secret is watched`() {
    val proxy =
        ServerSpec("velocity", ServerSource.Managed("4.3.1"), forwardingSecretFile = "secret")
    assertEquals(listOf("secret"), roots(PropelToml(proxy)) - roots(null).toSet())
  }
}
