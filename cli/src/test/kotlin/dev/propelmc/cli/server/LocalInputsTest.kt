package dev.propelmc.cli.server

import dev.propelmc.cli.config.FileCopy
import dev.propelmc.cli.config.PluginDescriptor
import dev.propelmc.cli.config.PluginJar
import dev.propelmc.cli.config.PluginSource
import dev.propelmc.cli.config.PropelToml
import dev.propelmc.cli.config.ServerSource
import dev.propelmc.cli.config.ServerSpec
import dev.propelmc.cli.propel.Blob
import dev.propelmc.cli.propel.RequestBody
import dev.propelmc.cli.propel.UploadedFile
import dev.propelmc.cli.propel.UploadedInputs
import dev.propelmc.cli.testing.pluginJar
import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class LocalInputsTest {

  @TempDir lateinit var temp: Path
  private val project
    get() = temp.resolve("project")

  private val paper = ServerSpec("paper", ServerSource.Managed("26.3"), eula = true)

  @BeforeEach
  fun setUp() {
    Files.createDirectory(project)
  }

  private fun write(path: String, text: String) {
    val file = project.resolve(path)
    Files.createDirectories(file.parent)
    Files.writeString(file, text)
  }

  private fun sha256(text: String) = Blob.of(text.toByteArray()).sha256

  private fun collect(recipe: PropelToml, provided: Map<String, ByteArray> = emptyMap()) =
      LocalInputs(project, provided.mapValues { RequestBody.of(it.value) }).collect(recipe)

  @Test
  fun `a recipe without local inputs needs nothing`() {
    val collected = collect(PropelToml(paper, plugins = listOf(PluginSource.Modrinth("a", "1"))))

    assertEquals(UploadedInputs(), collected.inputs)
    assertTrue(collected.blobs.isEmpty())
  }

  @Test
  fun `everything local is known by its place in the recipe`() {
    write("libs/a.jar", "a")
    write("mods/m.jar", "m")
    write("config.yml", "c")
    write("server.jar", "s")
    write("world/level.dat", "w")

    val collected =
        collect(
            PropelToml(
                paper.copy(source = ServerSource.Jar("server.jar")),
                plugins = listOf(PluginSource.Modrinth("lp", "1"), PluginSource.Path("libs/a.jar")),
                mods = listOf(PluginSource.Path("mods/m.jar")),
                files = listOf(FileCopy("config.yml", "plugins/A/config.yml")),
                world = "world",
            )
        )

    val world = collected.inputs.world!!
    assertEquals(
        UploadedInputs(
            plugins = mapOf(1 to listOf(UploadedFile("a.jar", sha256("a")))),
            mods = mapOf(0 to listOf(UploadedFile("m.jar", sha256("m")))),
            files = mapOf(0 to sha256("c")),
            world = world,
            serverJar = sha256("s"),
        ),
        collected.inputs,
    )
    assertEquals(
        listOf("a.jar", "m.jar", "config.yml", "world", "server.jar"),
        collected.blobs.map { it.name },
    )
    assertEquals(world, collected.blobs[3].blob.sha256)
  }

  @Test
  fun `a directory of plugins means its jars, in the order of their bytes`() {
    for (name in listOf("b.jar", "B.JAR", "ä.jar", ".hidden.jar", "readme.txt", "sub/c.jar")) {
      write("libs/$name", name)
    }
    Files.createDirectory(project.resolve("libs/dir.jar"))
    // A file system that ignores case has one of the two.
    val here =
        Files.list(project.resolve("libs")).use { list ->
          list.map { it.fileName.toString() }.toList()
        }

    val collected = collect(PropelToml(paper, plugins = listOf(PluginSource.Path("libs"))))

    val names = collected.inputs.plugins.getValue(0).map { it.name }
    assertEquals(listOf("B.JAR", "b.jar", "ä.jar").filter { it in here }, names)
  }

  @Test
  fun `the same content is uploaded once`() {
    write("a.yml", "same")
    write("b.yml", "same")

    val collected =
        collect(PropelToml(paper, files = listOf(FileCopy("a.yml", "a"), FileCopy("b.yml", "b"))))

    assertEquals(mapOf(0 to sha256("same"), 1 to sha256("same")), collected.inputs.files)
    assertEquals(listOf("a.yml"), collected.blobs.map { it.name })
  }

  @Test
  fun `provided content stands in for files that are not there`() {
    val collected =
        collect(
            PropelToml(
                paper,
                plugins = listOf(PluginSource.Path(".propel/session/companion.jar")),
                files = listOf(FileCopy(".propel/session/agent.jar", "agent.jar")),
            ),
            provided =
                mapOf(
                    ".propel/session/companion.jar" to "c".toByteArray(),
                    ".propel/session/agent.jar" to "a".toByteArray(),
                ),
        )

    assertEquals(
        UploadedInputs(
            plugins = mapOf(0 to listOf(UploadedFile("companion.jar", sha256("c")))),
            files = mapOf(0 to sha256("a")),
        ),
        collected.inputs,
    )
  }

  @Test
  fun `a plugin's jar is the project's own, or wherever Propel Dev has put it`() {
    write("libs/a.jar", "a")
    val inputs = LocalInputs(project)
    assertEquals(sha256("a"), inputs.jarOf(pluginJar(PluginDescriptor("a"))).sha256)
    val elsewhere = Files.writeString(temp.resolve("cached.jar"), "c")
    val source = PluginSource.Modrinth("c", "1")
    val cached = PluginJar(source, "c.jar", elsewhere, PluginDescriptor("c"))
    assertEquals(sha256("c"), inputs.jarOf(cached).sha256)
    val gone = pluginJar(PluginDescriptor("gone"))
    val problem = assertThrows(LocalInputException::class.java) { inputs.jarOf(gone) }.message
    assertEquals("plugins: \"libs/gone.jar\" does not exist", problem)
  }

  // ── Refusals ────────────────────────────────────────────────────────

  private fun refusal(recipe: PropelToml) =
      assertThrows(LocalInputException::class.java) { collect(recipe) }.message

  private fun plugin(path: String) = PropelToml(paper, plugins = listOf(PluginSource.Path(path)))

  @Test
  fun `what cannot be used is named with its place in the recipe`() {
    write("readme.txt", "x")
    write("empty/readme.txt", "x")

    assertEquals("plugins: \"gone.jar\" does not exist", refusal(plugin("gone.jar")))
    assertEquals("plugins: \"readme.txt\" is not a .jar file", refusal(plugin("readme.txt")))
    assertEquals("plugins: \"empty\" contains no .jar files", refusal(plugin("empty")))
    assertEquals(
        "files.src: \"empty\" is not a file",
        refusal(PropelToml(paper, files = listOf(FileCopy("empty", "x")))),
    )
    assertEquals(
        "server.jar: \"gone.jar\" does not exist",
        refusal(PropelToml(paper.copy(source = ServerSource.Jar("gone.jar")))),
    )
    assertEquals(
        "mods: \"../up.jar\" must be a path inside the project",
        refusal(PropelToml(paper, mods = listOf(PluginSource.Path("../up.jar")))),
    )
    assertEquals(
        "world.path: \"/world\" must be a path inside the project",
        refusal(PropelToml(paper, world = "/world")),
    )
  }

  @Test
  fun `a link may stay in the project and not leave it`() {
    assumeFalse(System.getProperty("os.name").startsWith("Windows"))
    write("build/a.jar", "a")
    Files.writeString(temp.resolve("outside.jar"), "x")
    Files.createDirectories(project.resolve("libs"))
    Files.createSymbolicLink(project.resolve("a.jar"), project.resolve("build/a.jar"))
    Files.createSymbolicLink(project.resolve("libs/o.jar"), temp.resolve("outside.jar"))
    Files.createSymbolicLink(project.resolve("o.jar"), temp.resolve("outside.jar"))

    assertEquals(1, collect(plugin("a.jar")).blobs.size)
    assertEquals(
        "plugins: \"o.jar\" leads out of the project; copy it in",
        refusal(plugin("o.jar")),
    )
    assertTrue(refusal(plugin("libs"))!!.contains("o.jar\" leads out of the project"))
  }
}
