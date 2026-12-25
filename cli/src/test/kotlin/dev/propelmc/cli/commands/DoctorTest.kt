package dev.propelmc.cli.commands

import com.google.gson.JsonParser
import dev.propelmc.cli.commands.Doctor.Status
import dev.propelmc.cli.gradle.BuildJdk
import dev.propelmc.cli.server.EmbeddedJars
import dev.propelmc.cli.ui.RecordingTerminal
import dev.propelmc.cli.ui.TerminalUI
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.DisabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir

class DoctorTest {

  @TempDir lateinit var temp: Path
  private val project by lazy { Files.createDirectories(temp.resolve("project")).toFile() }
  private val jdk by lazy { temp.resolve("jdk") }

  private var runtime = Doctor.JavaRuntime(Runtime.version(), Path.of("/jdk"), null) { true }
  private var embedded: () -> EmbeddedJars = { EmbeddedJars.load() }
  private var buildJdk: BuildJdk.Choice = BuildJdk.Choice.Default("this JVM")

  private fun doctor() = Doctor(project, runtime, { embedded() }, { buildJdk })

  private fun check(id: String) = doctor().checks().single { it.id == id }

  private fun said(id: String) =
      check(id).let { listOf(it.status.name, it.summary) + listOfNotNull(it.fix) }

  private fun jar(vararg names: String): ByteArray {
    val bytes = ByteArrayOutputStream()
    JarOutputStream(bytes).use { jar ->
      names.forEach {
        jar.putNextEntry(JarEntry(it))
        jar.closeEntry()
      }
    }
    return bytes.toByteArray()
  }

  // ── Java ────────────────────────────────────────────────────────────

  @Test
  fun `the bundled runtime is the one to run on`() {
    Files.createDirectories(jdk)
    runtime = Doctor.JavaRuntime(Runtime.Version.parse("21.0.9"), jdk, jdk) { true }
    assertEquals(listOf("PASS", "bundled Java 21.0.9"), said("dev.java"))
  }

  @Test
  fun `another one works, but propel dev would not use it`() {
    Files.createDirectories(jdk)
    runtime =
        Doctor.JavaRuntime(Runtime.Version.parse("25"), Path.of("/usr/lib/jvm/25"), jdk) { true }
    assertEquals(
        listOf(
            "WARN",
            "Java 25 at /usr/lib/jvm/25, not the one bundled in $jdk",
            "Start Propel Dev as 'propel dev'",
        ),
        said("dev.java"),
    )
  }

  @Test
  fun `an installation whose runtime is gone is not held against another`() {
    runtime =
        Doctor.JavaRuntime(Runtime.Version.parse("21"), Path.of("/usr/lib/jvm/21"), jdk) { true }
    assertEquals(listOf("PASS", "Java 21 at /usr/lib/jvm/21"), said("dev.java"))
  }

  @Test
  fun `one too old, or without a module that Propel Dev needs, is another Java's to run on`() {
    runtime = Doctor.JavaRuntime(Runtime.Version.parse("17.0.2"), Path.of("/j"), null) { true }
    assertEquals(
        listOf(
            "FAIL",
            "Java 17.0.2 at /j: Propel Dev needs 21 or later",
            "Run Propel Dev on Java 21 or later",
        ),
        said("dev.java"),
    )
    runtime = Doctor.JavaRuntime(Runtime.version(), Path.of("/j"), null) { it != "java.net.http" }
    assertEquals(
        listOf(
            "FAIL",
            "Java ${Runtime.version()} at /j lacks java.net.http",
            "Run Propel Dev on a full Java 21 or later",
        ),
        said("dev.java"),
    )
  }

  @Test
  fun `a bundled runtime that is broken is installed again`() {
    Files.createDirectories(jdk)
    runtime = Doctor.JavaRuntime(Runtime.Version.parse("21"), jdk, jdk) { it != "java.net.http" }
    assertEquals(
        listOf("FAIL", "bundled Java 21 lacks java.net.http", Doctor.REINSTALL),
        said("dev.java"),
    )
    runtime = Doctor.JavaRuntime(Runtime.Version.parse("17"), jdk, jdk) { true }
    assertEquals(Doctor.REINSTALL, check("dev.java").fix)
  }

  @Test
  fun `this JVM is what the build links the runtime from, and no installation`() {
    val current = Doctor.JavaRuntime.current()
    assertNull(current.bundled, "the tests run from classes, not from lib/propel-dev.jar")
    assertTrue(Doctor.JavaRuntime.MODULES.all(current.hasModule))
    assertTrue("java.base" in Doctor.JavaRuntime.MODULES)
  }

  // ── Jars ────────────────────────────────────────────────────────────

  @Test
  fun `the jars of this build are whole`() {
    assertEquals(
        listOf("PASS", "the companion plugin and the agent are readable"),
        said("dev.jars"),
    )
  }

  @Test
  fun `a jar that is broken is told apart`() {
    embedded = { EmbeddedJars(jar("Main.class"), ByteArray(0)) }
    assertEquals(
        listOf("FAIL", "the companion is incomplete; the agent is no jar"),
        said("dev.jars"),
    )
    runtime = Doctor.JavaRuntime(Runtime.version(), jdk, jdk) { true }
    assertEquals(Doctor.REINSTALL, check("dev.jars").fix, "an installation is installed again")
  }

  @Test
  fun `jars that are not there are said to be so`() {
    embedded = { error("propel-dev-agent.bin is missing") }
    assertEquals("propel-dev-agent.bin is missing", check("dev.jars").summary)
    embedded = { throw IOException("disk") }
    assertEquals("they cannot be read: disk", check("dev.jars").summary)
  }

  // ── JDK ─────────────────────────────────────────────────────────────

  @Test
  fun `the JDK for Gradle is said with where it was found`() {
    assertEquals(listOf("PASS", "this JVM"), said("dev.jdk"))
    buildJdk = BuildJdk.Choice.Home(Path.of("/opt/jdk"), "JAVA_HOME")
    assertEquals(listOf("PASS", "/opt/jdk (JAVA_HOME)"), said("dev.jdk"))
    buildJdk = BuildJdk.Choice.Missing
    assertEquals(
        listOf("WARN", "no JDK found", BuildJdk.MISSING),
        said("dev.jdk"),
    )
  }

  @Test
  fun `a JDK that cannot be looked for costs no other check`() {
    val doctor = Doctor(project, runtime, { embedded() }, { error("broken") })
    val jdk = doctor.checks().single { it.id == "dev.jdk" }
    assertEquals(Status.WARN, jdk.status)
    assertTrue(jdk.summary.contains("broken"), jdk.summary)
    assertEquals(listOf("dev.java", "dev.jars", "dev.jdk"), doctor.checks().map { it.id })
  }

  // ── Recipe ──────────────────────────────────────────────────────────

  @Test
  fun `outside a project there is no recipe to check`() {
    assertEquals(listOf("dev.java", "dev.jars", "dev.jdk"), doctor().checks().map { it.id })
  }

  @Test
  fun `a Gradle project without one is told how to get one`() {
    File(project, "settings.gradle").writeText("")
    assertEquals(
        listOf("SKIP", "this project has none: 'propel dev init' writes one"),
        said("dev.recipe"),
    )
  }

  @Test
  fun `a recipe is valid, or says what is wrong with it`() {
    File(project, "propel.toml").writeText("[server]\ntype = \"paper@1.21.11\"\neula = true\n")
    assertEquals(listOf("PASS", "valid, for paper@1.21.11"), said("dev.recipe"))

    File(project, "propel.toml").writeText("[server]\ntype = 1\n")
    val broken = check("dev.recipe")
    assertEquals(Status.FAIL to "Correct propel.toml", broken.status to broken.fix)
    // `propel doctor` shows the detail only with -v: the summary has to say what is wrong.
    assertEquals(broken.detail.orEmpty().lines().first(), broken.summary.substringBefore(", and "))
    assertTrue(broken.summary.isNotBlank() && "problem" !in broken.summary, broken.summary)

    File(project, "propel.toml").writeText("[server]\ntype = 1\neula = 2\n")
    val two = check("dev.recipe")
    val problems = two.detail.orEmpty().lines()
    assertTrue(problems.size > 1, "${two.detail}")
    assertEquals("${problems.first()}, and ${problems.size - 1} more", two.summary)
  }

  @Test
  @DisabledOnOs(OS.WINDOWS, disabledReason = "POSIX permissions")
  fun `a recipe that cannot be read fails`() {
    val file = File(project, "propel.toml").apply { writeText("[server]\n") }
    Files.setPosixFilePermissions(file.toPath(), PosixFilePermissions.fromString("---------"))
    assumeFalse(file.canRead(), "root reads it anyway")
    val check = check("dev.recipe")
    assertEquals(Status.FAIL, check.status)
    assertTrue(check.summary.startsWith("it cannot be read: "), check.summary)
  }

  // ── Output ──────────────────────────────────────────────────────────

  @Test
  fun `JSON is what propel doctor reads, and a failure ends with 1`() {
    File(project, "propel.toml").writeText("[server]\ntype = 1\n")
    buildJdk = BuildJdk.Choice.Missing
    val terminal = RecordingTerminal()

    assertEquals(1, doctor().run(TerminalUI(terminal, quiet = true), json = true))

    val checks =
        JsonParser.parseString(terminal.data.single()).asJsonObject.getAsJsonArray("checks")
    val rows = checks.map { it.asJsonObject }
    assertEquals(listOf("pass", "pass", "warn", "fail"), rows.map { it.get("status").asString })
    assertEquals(
        setOf("id", "title", "status", "summary"),
        rows[0].keySet(),
        "no fix or detail where there is none",
    )
    assertEquals(setOf("id", "title", "status", "summary", "fix", "detail"), rows[3].keySet())
    assertEquals("JDK for Gradle", rows[2].get("title").asString)
  }

  @Test
  fun `people see each check, what to do, and how it ends`() {
    val terminal = RecordingTerminal()
    File(project, "build.gradle.kts").writeText("")
    buildJdk = BuildJdk.Choice.Missing

    assertEquals(0, doctor().run(TerminalUI(terminal), json = false))

    assertEquals(emptyList<String>(), terminal.writes, "it is what was asked for, so on stdout")
    val said = terminal.data
    val missing = said.indexOf("⚠ JDK for Gradle: no JDK found")
    assertEquals("  ${BuildJdk.MISSING}", said[missing + 1], "$said")
    assertTrue(
        "- propel.toml: this project has none: 'propel dev init' writes one" in said,
        "$said",
    )
    assertEquals("✓ Propel Dev is ready", said.last())

    File(project, "propel.toml").writeText("[server]\ntype = 1\n")
    val failed = RecordingTerminal()
    assertEquals(1, doctor().run(TerminalUI(failed), json = false))
    assertTrue("  Correct propel.toml" in failed.data, "${failed.data}")
    assertEquals("✗ Propel Dev has a problem", failed.data.last())
  }
}
