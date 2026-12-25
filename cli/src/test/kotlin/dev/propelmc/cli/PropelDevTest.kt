package dev.propelmc.cli

import com.github.ajalt.clikt.testing.test
import com.google.gson.JsonParser
import dev.propelmc.cli.commands.DevCommand
import dev.propelmc.cli.commands.DevOptions
import dev.propelmc.cli.commands.Doctor
import dev.propelmc.cli.gradle.BuildJdk
import dev.propelmc.cli.propel.PropelUnreachableException
import dev.propelmc.cli.server.EmbeddedJars
import dev.propelmc.cli.testing.RenderTestBase
import dev.propelmc.cli.testing.testServices
import dev.propelmc.cli.testing.testWarmUp
import dev.propelmc.cli.ui.assertEmittedInOrder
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
    val variables = environmentOf(environment)
    val noPropel = { _: (String) -> Unit -> throw PropelUnreachableException("nobody there") }
    DevCommand(ui.first, prompts, variables, noPropel, testServices(warmUp), doctor) {
      sessions += it
    }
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

    assertTrue("dev warm --refresh" in named, "$named")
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
    for (command in listOf("new", "init", "clean", "warm", "--doctor", "'propel box'")) {
      assertTrue(help.output.contains(command), command)
    }
    assertTrue(sessions.isEmpty())
  }

  @Test
  fun `create, and dev from before, are no commands any more`() {
    for (old in listOf("create", "dev", "build")) {
      assertEquals(14, program.exitCode(old), old)
      terminal.assertEmittedInOrder("No such subcommand $old", "Run 'propel dev --help'")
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
    assertEquals(14, program.exitCode("init"))

    assertTrue(terminal.writes.any { it.contains("There is no Gradle project") })
    assertTrue(sessions.isEmpty())
  }

  @Test
  fun `clean does not start a session`() {
    assertEquals(0, program.exitCode("clean", "--all", "--yes"))

    assertTrue(terminal.writes.any { it.contains("Nothing to clean") })
    assertTrue(sessions.isEmpty())
  }

  @Test
  fun `warm does not start a session`() {
    assertEquals(14, program.exitCode("warm"))

    assertTrue(terminal.writes.any { it.contains("The Minecraft EULA isn't accepted") })
    assertTrue(sessions.isEmpty())
  }

  // ── --doctor ────────────────────────────────────────────────────────

  @Test
  fun `--doctor --json answers as propel doctor reads it`() {
    writeRecipe()

    assertEquals(0, program.exitCode("--doctor", "--json"))
    assertEquals(emptyList<String>(), terminal.writes, "a program reads the answer alone")
    val checks =
        JsonParser.parseString(terminal.data.single()).asJsonObject.getAsJsonArray("checks")
    assertEquals(
        listOf("dev.java", "dev.jars", "dev.jdk", "dev.recipe"),
        checks.map { it.asJsonObject.get("id").asString },
    )
    assertTrue(checks.all { it.asJsonObject.get("status").asString == "pass" }, "$checks")
    assertTrue(sessions.isEmpty())
  }

  @Test
  fun `PROPEL_JSON is --json`() {
    environment = mapOf("PROPEL_JSON" to "1")

    program.exitCode("--doctor")

    assertTrue(terminal.data.single().startsWith("{\"checks\":["), "${terminal.data}")
  }

  @Test
  fun `a failed check ends with 1`() {
    write("propel.toml", "[server]\ntype = 1\n")

    assertEquals(1, program.exitCode("--doctor", "--json"))
    assertTrue(terminal.data.single().contains("\"status\":\"fail\""), "${terminal.data}")
  }

  @Test
  fun `--doctor without --json is for people`() {
    assertEquals(0, program.exitCode("--doctor"))

    assertTrue(terminal.data.any { it.contains("Propel Dev is ready") })
    assertFalse(terminal.data.any { it.contains("{") })
  }

  // ── What every command has ──────────────────────────────────────────

  @Test
  fun `a command without an answer for programs refuses --json, in JSON`() {
    writeRecipe()
    val withJson = mutableListOf(listOf("--json"))
    for (command in listOf("new", "init", "clean", "warm")) {
      withJson += listOf(command, "--json")
      withJson += listOf("--json", command)
    }
    for (args in withJson) {
      val (ui, terminal) = newUi()
      val result =
          DevCommand(ui, newPrompts(terminal), environmentOf()) { sessions += it }
              .result(*args.toTypedArray())
      assertEquals(14, result.statusCode, "$args")
      val error = JsonParser.parseString(result.stderr).asJsonObject.getAsJsonObject("error")
      assertEquals("invalid_argument", error.get("code").asString)
      assertTrue(error.get("message").asString.endsWith("has no JSON output"), "$error")
      assertEquals(emptyList<String>(), terminal.writes + terminal.data, "$args")
    }
    assertTrue(sessions.isEmpty())
  }

  @Test
  fun `PROPEL_JSON starts no session either`() {
    writeRecipe()
    environment = mapOf("PROPEL_JSON" to "1")

    val result = program.result()

    assertEquals(14, result.statusCode)
    assertTrue("'propel dev' has no JSON output" in result.stderr, result.stderr)
    assertTrue(sessions.isEmpty())
  }

  @Test
  fun `wrong arguments are answered in JSON where JSON was asked for`() {
    val result = program.result("clean", "--xyz", "--json")

    assertEquals(14, result.statusCode)
    val error = JsonParser.parseString(result.stderr).asJsonObject.getAsJsonObject("error")
    assertEquals("No such option --xyz", error.get("message").asString)
    assertEquals("Run 'propel dev clean --help' for the options", error.get("hint").asString)
  }

  @Test
  fun `the options of all commands go before and after the subcommand`() {
    val nowhere = "http://127.0.0.1:1"
    for (args in
        listOf(
            listOf("-q", "--host", nowhere, "clean", "-y"),
            listOf("clean", "-y", "-q", "--host", nowhere),
        )) {
      val (ui, terminal) = newUi()
      val variables = environmentOf(mapOf("PROPEL_HOST" to "http://127.0.0.1:2"))
      assertEquals(
          0,
          DevCommand(ui, newPrompts(terminal), variables) {}.exitCode(*args.toTypedArray()),
      )
      assertTrue(ui.quiet, "$args")
      assertEquals(nowhere, variables.variable("PROPEL_HOST"), "$args")
    }
  }

  @Test
  fun `an option of the session goes before no subcommand`() {
    for (args in listOf("--doctor warm", "--port=25570 new x", "--eula warm")) {
      assertEquals(14, program.exitCode(*args.split(' ').toTypedArray()), args)
      terminal.assertEmittedInOrder("is for 'propel dev' alone", "--help' for the options")
    }
    assertFalse(file("x").exists())
  }

  @Test
  fun `help is --help, for a command too`() {
    assertEquals(program.result("--help").output, program.result("help").output)
    assertEquals(program.result("new", "--help").output, program.result("help", "new").output)
    assertTrue(program.result("help", "new").output.startsWith("Usage: propel dev new "))
    assertEquals(14, program.exitCode("help", "bogus"))
    terminal.assertEmittedInOrder("No such subcommand bogus")
    for (args in listOf("-q", "-v", "--json", "--host http://127.0.0.1:1")) {
      val result = program.result("help", "new", *args.split(' ').toTypedArray())
      assertEquals(program.result("new", "--help").output, result.output, args)
      assertEquals(0, result.statusCode, args)
    }
  }

  @Test
  fun `there is no completion of its own, which propel has`() {
    assertEquals(14, program.exitCode("--generate-completion", "bash"))
  }

  private companion object {
    /**
     * The commands of `propel` itself, by its `PLATFORM`, that every release of it has, and those
     * of Propel Box.
     */
    val PROPELS_OWN =
        setOf("install", "update", "uninstall", "config", "doctor", "version", "box", "run")
  }
}
