package dev.propelmc.cli

import com.github.ajalt.clikt.testing.test
import com.google.gson.JsonParser
import dev.propelmc.cli.commands.DevCommand
import dev.propelmc.cli.commands.DevOptions
import dev.propelmc.cli.commands.Doctor
import dev.propelmc.cli.gradle.BuildJdk
import dev.propelmc.cli.server.EmbeddedJars
import dev.propelmc.cli.testing.RenderTestBase
import dev.propelmc.cli.testing.testServices
import dev.propelmc.cli.testing.testWarmUp
import java.io.File
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/**
 * The program from its arguments on. `propel dev …` runs it with what follows `dev` (`dispatch.rs`
 * of `propelmc/propel` passes the rest of the command line as it is), so `propel dev new x` is
 * `propel-dev new x`, and `propel dev` alone is `propel-dev`.
 */
class PropelDevTest : RenderTestBase() {

  @BeforeEach
  fun aProject() {
    write("build.gradle.kts", "")
  }

  // Lazy: the commands take the working directory when they are made.
  private val ui by lazy { newUi() }
  private val terminal by lazy { ui.second }
  private val sessions = mutableListOf<DevOptions>()
  private var environment = emptyMap<String, String>()
  private val program by lazy {
    val prompts = newPrompts(terminal)
    val warmUp = testWarmUp(ui.first, home.toPath().resolve("cache"))
    val doctor = {
      Doctor(
          canonicalTempDir,
          Doctor.JavaRuntime(Runtime.version(), Path.of("/jdk"), null) { true },
          { EmbeddedJars.load() },
          { BuildJdk.Choice.Default("this JVM") },
      )
    }
    DevCommand(ui.first, prompts, environment, testServices(warmUp), doctor) { sessions += it }
  }

  private fun writeRecipe() =
      write("propel.toml", "[server]\ntype = \"paper@1.21.11\"\neula = true\n")

  @Test
  fun `without arguments it is the dev session`() {
    writeRecipe()

    assertEquals(0, program.exitCode())
    assertEquals(0, program.exitCode("--fresh-world", "--port", "25570"))

    assertEquals(listOf(null, 25570), sessions.map { it.port })
  }

  /** Whoever reads one types it. So what a text puts in quotes has to be there. */
  @Test
  fun `every command that a text names is there`() {
    val names = Regex("['`]propel ([a-z][^'`\n]*)['`]")
    val sources = listOf("cli", "companion-plugin", "gradle-plugin").map { File("../$it/src/main") }
    val named =
        sources
            .flatMap { it.walk().filter { file -> file.extension == "kt" } }
            .flatMap { file ->
              val code = file.readLines().filterNot(::isComment).joinToString("\n")
              names.findAll(code.replace(Regex("\" \\+\\s+\""), "")).map { it.groupValues[1] }
            }
            .toSet()

    assertTrue("dev exec --help" in named, "$named")
    assertEquals(emptyList<String>(), named.filterNot { isThere(it.split(' ')) })
  }

  private fun isComment(line: String) = listOf("//", "/*", "*").any(line.trim()::startsWith)

  private fun isThere(words: List<String>): Boolean {
    if (words.first() != "dev") return words.first() in PROPELS_OWN
    val (options, names) = words.drop(1).partition { it.startsWith("--") }
    val command =
        if (names.firstOrNull() in listOf(null, "native")) program
        else program.registeredSubcommands().find { it.commandName == names.first() }
    val known = command?.registeredOptions()?.flatMap { it.names }.orEmpty() + "--help"
    return command != null && known.containsAll(options)
  }

  @Test
  fun `--version prints the version alone`() {
    val result = program.test("--version")
    assertEquals("propel-dev dev\n", result.output)
    assertEquals(0, result.statusCode)
  }

  @Test
  fun `--help names it propel dev and lists the subcommands`() {
    val help = program.test("--help")
    assertEquals(0, help.statusCode)
    assertTrue(help.output.startsWith("Usage: propel dev "), help.output)
    for (command in listOf("new", "init", "clean", "warm", "--doctor")) {
      assertTrue(help.output.contains(command), command)
    }
    assertTrue(sessions.isEmpty())
  }

  @Test
  fun `create, and dev from before, are no commands any more`() {
    for (old in listOf("create", "dev", "build")) {
      val unknown = program.test(old)
      assertEquals(1, unknown.statusCode, old)
      assertTrue(unknown.output.contains("no such subcommand $old"), unknown.output)
    }
    assertTrue(sessions.isEmpty())
  }

  @Test
  fun `new makes a project`() {
    assertEquals(0, program.exitCode("new", "first"))

    assertTrue(file("first/propel.toml").isFile)
    assertTrue(sessions.isEmpty())
  }

  @Test
  fun `init does not start a session`() {
    file("build.gradle.kts").delete()
    assertEquals(1, program.exitCode("init"))

    assertTrue(terminal.writes.any { it.contains("There is no Gradle project") })
    assertTrue(sessions.isEmpty())
  }

  @Test
  fun `clean does not start a session`() {
    assertEquals(0, program.exitCode("clean", "--all", "--force"))

    assertTrue(terminal.writes.any { it.contains("Nothing to clean") })
    assertTrue(sessions.isEmpty())
  }

  @Test
  fun `warm does not start a session`() {
    assertEquals(1, program.exitCode("warm"))

    assertTrue(terminal.writes.any { it.contains("the Minecraft EULA is not accepted") })
    assertTrue(sessions.isEmpty())
  }

  // ── --doctor ────────────────────────────────────────────────────────

  @Test
  fun `--doctor --json answers as propel doctor reads it`() {
    writeRecipe()

    val result = program.test("--doctor --json")

    assertEquals(0, result.statusCode)
    val checks =
        JsonParser.parseString(terminal.writes.single()).asJsonObject.getAsJsonArray("checks")
    assertEquals(
        listOf("java", "jars", "jdk", "recipe"),
        checks.map { it.asJsonObject.get("id").asString },
    )
    assertTrue(checks.all { it.asJsonObject.get("status").asString == "pass" }, "$checks")
    assertTrue(sessions.isEmpty())
  }

  @Test
  fun `PROPEL_JSON is --json`() {
    environment = mapOf("PROPEL_JSON" to "1")

    program.test("--doctor")

    assertTrue(terminal.writes.single().startsWith("{\"checks\":["), "${terminal.writes}")
  }

  @Test
  fun `a failed check ends with 1`() {
    write("propel.toml", "[server]\ntype = 1\n")

    val result = program.test("--doctor --json")

    assertEquals(1, result.statusCode)
    assertTrue(terminal.writes.single().contains("\"status\":\"fail\""), "${terminal.writes}")
  }

  @Test
  fun `--doctor without --json is for people`() {
    assertEquals(0, program.exitCode("--doctor"))

    assertTrue(terminal.writes.any { it.contains("Propel Dev is ready") })
    assertFalse(terminal.writes.any { it.contains("{") })
  }

  @Test
  fun `--json alone is a usage error`() {
    val result = program.test("--json")

    assertEquals(1, result.statusCode)
    assertTrue(result.output.contains("--json goes with --doctor"), result.output)
    assertTrue(sessions.isEmpty())
  }

  @Test
  fun `PROPEL_JSON starts no session either`() {
    writeRecipe()
    environment = mapOf("PROPEL_JSON" to "1")

    val result = program.test("")

    assertEquals(1, result.statusCode)
    assertTrue(result.output.contains("--json goes with --doctor"), result.output)
    assertTrue(sessions.isEmpty())
  }

  @Test
  fun `--doctor and --json go with no subcommand`() {
    for (args in listOf("--doctor warm", "--json new x")) {
      val result = program.test(args)
      assertEquals(1, result.statusCode, args)
      assertTrue(result.output.contains("go before no subcommand"), result.output)
    }
    assertFalse(file("x").exists())
  }

  @Test
  fun `there is no completion of its own, which propel has`() {
    assertEquals(1, program.test("--generate-completion bash").statusCode)
  }

  private companion object {
    /** The commands of `propel` itself, by its `PLATFORM`, that every release of it has. */
    val PROPELS_OWN = setOf("install", "update", "uninstall", "config", "doctor", "version")
  }
}
