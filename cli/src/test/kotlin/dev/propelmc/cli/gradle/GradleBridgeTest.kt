package dev.propelmc.cli.gradle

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
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class GradleBridgeTest {

  @TempDir lateinit var tempDir: File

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
        event<StatusEvent>(gradle, "getProgress" to (45L shl 20), "getTotal" to (130L shl 20))
    )
    assertTrue(terminal.writes.any { "45 of 130 MiB" in it }, "${terminal.writes}")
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
            paperVersion = "1.21",
            mainClass = "x.X",
            pluginName = "X",
            version = "1.0",
        )
    assertEquals(meta, MetadataResult.Success(meta).metadataOrNull)
  }

  @Test
  fun `MetadataResult NoPlugin exposes null via metadataOrNull`() {
    assertNull(MetadataResult.NoPlugin.metadataOrNull)
  }

  @Test
  fun `MetadataResult TaskFailed exposes null via metadataOrNull`() {
    assertNull(MetadataResult.TaskFailed().metadataOrNull)
  }
}
