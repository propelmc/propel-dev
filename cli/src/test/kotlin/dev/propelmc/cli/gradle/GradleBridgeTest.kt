package dev.propelmc.cli.gradle

import dev.propelmc.cli.config.PluginDescriptor
import dev.propelmc.cli.ui.RecordingTerminal
import dev.propelmc.cli.ui.TerminalUI
import java.io.File
import java.lang.reflect.Proxy
import java.net.URI
import org.gradle.tooling.events.FinishEvent
import org.gradle.tooling.events.ProgressEvent
import org.gradle.tooling.events.StartEvent
import org.gradle.tooling.events.StatusEvent
import org.gradle.tooling.events.download.FileDownloadOperationDescriptor
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class GradleBridgeTest {

  @TempDir lateinit var tempDir: File

  private fun fixture(name: String): String =
      checkNotNull(javaClass.getResource("/fixtures/$name")) { "no fixture $name" }.readText()

  // ── Compile errors ────────────────────────────────────────────────
  // The fixtures are the stderr of real failed builds: Gradle 9.4.1, Kotlin 2.3.20, Java 21.

  @Test
  fun `parses real kotlinc output`() {
    val file = "/private/tmp/kc/src/main/kotlin/com/example/Main.kt"
    assertEquals(
        listOf(
            CompileError(file, 4, "Unresolved reference 'foo'."),
            CompileError(
                file,
                6,
                "Initializer type mismatch: expected 'Int', actual 'String'.",
            ),
        ),
        GradleBridge.compileErrors(fixture("gradle-kotlinc-errors.txt")),
    )
  }

  @Test
  fun `parses real javac output, whose errors Gradle prints twice`() {
    val file = "/private/tmp/kc/src/main/java/com/example/Main.java"
    assertEquals(
        listOf(
            CompileError(file, 4, "incompatible types: String cannot be converted to int"),
            CompileError(file, 5, "cannot find symbol"),
        ),
        GradleBridge.compileErrors(fixture("gradle-javac-errors.txt")),
    )
  }

  @Test
  fun `errors of both compilers come out in the order they were printed`() {
    val output =
        "e: file:///p/A.kt:1:2 first\n/p/B.java:3: error: second\ne: file:///p/C.kt:5:6 third"
    assertEquals(
        listOf("first", "second", "third"),
        GradleBridge.compileErrors(output).map { it.message },
    )
  }

  @Test
  fun `a kotlinc path is percent-decoded and a javac path is taken as it is`() {
    fun fileOf(line: String) = GradleBridge.compileErrors(line).single().file

    assertEquals("/p/my plugin/A+B é.kt", fileOf("e: file:///p/my%20plugin/A+B%20%C3%A9.kt:1:2 x"))
    assertEquals("/p/100%/A.kt", fileOf("e: file:///p/100%/A.kt:1:2 x"))
    assertEquals("/p/my%20plugin/A.java", fileOf("/p/my%20plugin/A.java:1: error: x"))
  }

  @Test
  fun `Windows paths keep their drive`() {
    fun fileOf(line: String) = GradleBridge.compileErrors(line).single().file

    assertEquals("C:/work/Main.kt", fileOf("e: file:///C:/work/Main.kt:1:2 x"))
    assertEquals("C:\\work\\Main.java", fileOf("C:\\work\\Main.java:10: error: ';' expected"))
  }

  @Test
  fun `warnings and progress lines are no errors`() {
    val output =
        """
        > Task :compileKotlin FAILED
        w: file:///p/A.kt:5:1 deprecated API
        /p/Foo.java:5: warning: deprecated API
        BUILD FAILED in 2s
        3 actionable tasks: 1 executed, 2 up-to-date
        * What went wrong:
        """
            .trimIndent()
    assertEquals(emptyList<CompileError>(), GradleBridge.compileErrors(output))
  }

  // ── The JDK ───────────────────────────────────────────────────────

  @Test
  fun `without a JDK no build is tried, and the user is told why`() {
    val terminal = RecordingTerminal()
    GradleBridge(tempDir, TerminalUI(terminal)) { BuildJdk.Choice.Missing }
        .use { bridge ->
          assertEquals(MetadataResult.TaskFailed(listOf(BuildJdk.MISSING)), bridge.metadata())
          assertEquals(MetadataResult.TaskFailed(listOf(BuildJdk.MISSING)), bridge.metadataFast())
        }
    assertTrue(terminal.writes.any { BuildJdk.MISSING in it }, "${terminal.writes}")
  }

  // ── Gradle's own download ─────────────────────────────────────────

  @Test
  fun `the download of Gradle is said once, and other downloads are not`() {
    val terminal = RecordingTerminal()
    val bridge = GradleBridge(tempDir, TerminalUI(terminal))
    val gradle = "https://services.gradle.org/distributions/gradle-9.4.1-bin.zip"
    for (uri in listOf("https://repo.example.org/a/gradle-9.4.1.jar", gradle)) {
      bridge.onDownload(event<StartEvent>(uri))
    }
    assertEquals(
        1,
        terminal.writes.count { "downloads Gradle 9.4.1" in it },
        "${terminal.writes}",
    )

    bridge.onDownload(
        event<StatusEvent>(gradle, "getProgress" to 45_000_000L, "getTotal" to 130_000_000L)
    )
    assertTrue(terminal.writes.any { "45 of 130 MB" in it }, "${terminal.writes}")
    bridge.onDownload(event<FinishEvent>(gradle))
    assertTrue(terminal.writes.any { "starting Gradle 9.4.1" in it }, "${terminal.writes}")
  }

  private inline fun <reified T : ProgressEvent> event(
      uri: String,
      vararg values: Pair<String, Any>,
  ): T {
    val download = answering<FileDownloadOperationDescriptor>(mapOf("getUri" to URI(uri)))
    return answering<T>(mapOf("getDescriptor" to download) + values)
  }

  /** A [T] whose methods return what [values] has under their names. */
  private inline fun <reified T> answering(values: Map<String, Any>): T =
      Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, _ ->
        values.getValue(method.name)
      } as T

  // ── metadata.json ─────────────────────────────────────────────────

  private fun bridge() = GradleBridge(tempDir, TerminalUI(RecordingTerminal()))

  private fun parse(json: String): ProjectMetadata? =
      bridge().parseMetadataFile(File(tempDir, "metadata.json").apply { writeText(json) })

  @Test
  fun `a name is what the server makes of it`() {
    assertEquals("My_Shop", parse("""{"jarPath":"a.jar","pluginName":"My Shop"}""")?.pluginName)
  }

  @Test
  fun `parses a real metadata json`() {
    val project = "/home/u/modeseltest"
    assertEquals(
        ProjectMetadata(
            jarPath = "build/libs/modeseltest-1.0.0.jar",
            paperApiVersion = "1.21",
            mainClass = "me.dev.modeseltest.Modeseltest",
            pluginName = "Modeseltest",
            projectDir = project,
            version = "1.0.0",
            classesDir = "$project/build/classes/java/main",
            classesDirs = listOf("$project/build/classes/java/main"),
            resourcesDir = "$project/build/resources/main",
            runtimeClasspath =
                listOf(
                    "/home/u/.gradle/caches/modules-2/files-2.1/dev.jorel/commandapi-bukkit-shade/" +
                        "10.1.2/132e19eaa0cf25d338cec7a0c3f2217866d5b3a1/" +
                        "commandapi-bukkit-shade-10.1.2.jar"
                ),
            load = "POSTWORLD",
            apiVersion = "1.21",
        ),
        parse(fixture("metadata-commandapi-real.json")),
    )
  }

  @Test
  fun `reads what makes a plugin need native mode`() {
    val metadata =
        parse(
            """{"jarPath":"a.jar","load":"STARTUP","bootstrapper":"com.acme.Boot","paperPlugin":true}"""
        )!!
    assertEquals("STARTUP", metadata.load)
    assertEquals("com.acme.Boot", metadata.bootstrapper)
    assertTrue(metadata.paperPlugin)
  }

  @Test
  fun `reads what the plugin is to others`() {
    val metadata =
        parse(
            """{"jarPath":"a.jar","pluginName":"Shop","depend":["Vault"],"softdepend":["My Lib"],""" +
                """"loadbefore":["Signs"],"provides":["Market"]}"""
        )!!
    assertEquals(
        PluginDescriptor(
            "Shop",
            provides = listOf("Market"),
            depend = listOf("Vault"),
            softdepend = listOf("My_Lib"),
            loadbefore = listOf("Signs"),
        ),
        metadata.descriptor,
    )
  }

  @Test
  fun `a metadata json without a jar path is unusable, and anything else has a default`() {
    assertNull(parse("""{"pluginName":"X"}"""))
    val metadata = parse("""{"jarPath":"a.jar","depend":["A",3]}""")!!
    assertEquals("unknown", metadata.pluginName)
    assertEquals(tempDir.absolutePath, metadata.projectDir)
    assertEquals(listOf("A"), metadata.depend, "a wrongly typed entry is dropped")
    assertFalse(metadata.paperPlugin)
  }

  @Test
  fun `class output directories fall back to the single one`() {
    val metadata = ProjectMetadata("a.jar", "1.21", "a.A", "A", "/p", "1")
    assertEquals(emptyList<String>(), metadata.effectiveClassesDirs)
    assertEquals(listOf("/c"), metadata.copy(classesDir = "/c").effectiveClassesDirs)
    assertEquals(
        listOf("/a", "/b"),
        metadata.copy(classesDir = "/c", classesDirs = listOf("/a", "/b")).effectiveClassesDirs,
    )
  }

  @Test
  fun `the agent records the main class's parent package, but never a top-level one`() {
    fun recorded(mainClass: String) =
        ProjectMetadata("a.jar", "1.21", mainClass, "A", "/p", "1").recordedPackages

    assertEquals(listOf("com.acme"), recorded("com.acme.plugin.Main"))
    assertEquals(listOf("com.acme"), recorded("com.acme.Main"))
    assertEquals(listOf("acme"), recorded("acme.Main"))
    assertEquals(emptyList<String>(), recorded("Main"))
    assertEquals(emptyList<String>(), recorded("unknown"))
  }

  // ── isTaskNotFoundMessage ─────────────────────────────────────────
  // Pins the Gradle error-message wordings that the metadata path relies on to distinguish
  // "gradle plugin not applied" from "metadata task failed." If a future Gradle bump changes these
  // strings, these tests break loudly instead of silently routing a missing-task error down the
  // generic task-failed path.

  @Test
  fun `isTaskNotFoundMessage matches classic not-found wording`() {
    val msg = "Task 'propelMetadata' not found in root project 'my-plugin'."
    assertTrue(GradleBridge.isTaskNotFoundMessage(msg, "propelMetadata"))
  }

  @Test
  fun `isTaskNotFoundMessage matches cannot-locate wording`() {
    val msg = "Cannot locate tasks that match 'propelMetadata' as task 'propelMetadata' not found"
    assertTrue(GradleBridge.isTaskNotFoundMessage(msg, "propelMetadata"))
  }

  @Test
  fun `isTaskNotFoundMessage matches lowercase variant`() {
    val msg = "task 'propelMetadata' not found in project"
    assertTrue(GradleBridge.isTaskNotFoundMessage(msg, "propelMetadata"))
  }

  @Test
  fun `isTaskNotFoundMessage rejects unrelated errors`() {
    val msg =
        "Execution failed for task ':propelMetadata'. Metadata generation failed for file Foo.kt"
    assertEquals(false, GradleBridge.isTaskNotFoundMessage(msg, "propelMetadata"))
  }

  @Test
  fun `isTaskNotFoundMessage rejects null message`() {
    assertEquals(false, GradleBridge.isTaskNotFoundMessage(null, "propelMetadata"))
  }

  @Test
  fun `isTaskNotFoundMessage is task-name specific`() {
    val msg = "Task 'propelMetadata' not found in root project"
    // Looking for a different task — should not match
    assertEquals(false, GradleBridge.isTaskNotFoundMessage(msg, "otherTask"))
  }

  // ── MetadataResult ────────────────────────────────────────────────

  @Test
  fun `MetadataResult Success exposes metadata via metadataOrNull`() {
    val meta =
        ProjectMetadata(
            jarPath = "build/libs/x.jar",
            paperApiVersion = "1.21",
            mainClass = "x.X",
            pluginName = "X",
            projectDir = "/p",
            version = "1.0",
        )
    assertEquals(meta, MetadataResult.Success(meta).metadataOrNull)
  }

  @Test
  fun `MetadataResult PluginNotApplied exposes null via metadataOrNull`() {
    assertNull(MetadataResult.PluginNotApplied.metadataOrNull)
  }

  @Test
  fun `MetadataResult TaskFailed exposes null via metadataOrNull`() {
    assertNull(MetadataResult.TaskFailed().metadataOrNull)
  }

  // ── The last build ────────────────────────────────────────────────

  @Test
  fun `knows what the last build said, if it can be read`() {
    val bridge = GradleBridge(tempDir, TerminalUI(RecordingTerminal()))
    val file = File(tempDir, "build/propel/metadata.json")
    assertNull(bridge.lastMetadata(), "there was none")
    file.parentFile.mkdirs()
    file.writeText(fixture("metadata-commandapi-real.json"))
    assertEquals("build/libs", File(bridge.lastMetadata()!!.jarPath).parent)
    for (broken in listOf("", "{\"jarPath\": \"bui", "{}", "[]")) {
      file.writeText(broken)
      assertNull(bridge.lastMetadata(), broken)
    }
  }
}
