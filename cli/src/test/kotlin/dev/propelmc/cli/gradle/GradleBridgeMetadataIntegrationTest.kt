package dev.propelmc.cli.gradle

import dev.propelmc.cli.ui.RecordingTerminal
import dev.propelmc.cli.ui.TerminalUI
import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/**
 * End-to-end integration tests that drive the real Gradle Tooling API against tiny scratch projects
 * to verify [GradleBridge.metadata]'s exception classification.
 *
 * These tests close the gap left by `GradleBridgeTest` (which only exercises message-string helpers
 * in isolation) and the mode render tests (which fake the bridge entirely). The scenario they
 * protect against is concrete: a future Gradle version drifts its error wording in a way that makes
 * [GradleBridge.isTaskNotFoundMessage] return false for a real "task not found" exception, or true
 * for a real compile-error exception. Either drift would silently regress the `propel dev` UX
 * (compile errors falsely routed to the `dev init` hint, or vice versa) with no unit-test failure.
 *
 * Tagged `slow` because each test spins up a Gradle daemon and configures a fresh project — first
 * run on a machine can take ~30s. The Tooling API client version (`libs.versions.toml`:
 * gradle-tooling) determines the daemon version used when the scratch project has no wrapper.
 */
@Tag("slow")
class GradleBridgeMetadataIntegrationTest {

  @TempDir lateinit var tempDir: File

  private fun newBridge() = GradleBridge(tempDir, TerminalUI(RecordingTerminal()))

  /**
   * Minimal Java project with **no** `propelMetadata` task. The Tooling API throws a
   * GradleConnectionException whose cause chain mentions "Task 'propelMetadata' not found"; this
   * verifies [GradleBridge.isTaskNotFoundMessage] still matches that real wording end-to-end.
   */
  @Test
  fun `metadata returns PluginNotApplied when propelMetadata task is absent`() {
    File(tempDir, "settings.gradle.kts").writeText("rootProject.name = \"scratch\"\n")
    File(tempDir, "build.gradle.kts").writeText("plugins { java }\n")

    newBridge().use { bridge -> assertEquals(MetadataResult.PluginNotApplied, bridge.metadata()) }
  }

  /**
   * Java project that declares `propelMetadata` (transitively depending on `compileJava`, mirroring
   * the production gradle plugin) plus a deliberate syntax error in source. Verifies that a real
   * compile-error exception chain does **not** match [GradleBridge.isTaskNotFoundMessage] and is
   * therefore routed to [MetadataResult.TaskFailed], not [MetadataResult.PluginNotApplied]. This is
   * the regression guard for a project with a typo being told to install the plugin.
   */
  @Test
  fun `metadata returns TaskFailed when propelMetadata exists but compile fails`() {
    File(tempDir, "settings.gradle.kts").writeText("rootProject.name = \"scratch\"\n")
    File(tempDir, "build.gradle.kts")
        .writeText(
            """
            plugins { java }
            tasks.register("propelMetadata") {
              dependsOn(tasks.named("compileJava"))
            }
            """
                .trimIndent()
        )
    val srcDir = File(tempDir, "src/main/java/com/example").apply { mkdirs() }
    File(srcDir, "Bad.java").writeText("package com.example; public class Bad { void x { } }\n")

    val terminal = RecordingTerminal()
    val ui = TerminalUI(terminal)
    GradleBridge(tempDir, ui).use { bridge ->
      val reason = (bridge.metadata() as MetadataResult.TaskFailed).reason.single()
      assertTrue(reason.startsWith("src/main/java/com/example/Bad.java:1: "), reason)
    }
    // The compile error itself must reach the user, with the file as a path in their project.
    assertTrue(
        terminal.writes.any {
          it.contains("src/main/java/com/example/Bad.java") && !it.contains(tempDir.name)
        },
        "expected compile error file path to be rendered, got: ${terminal.writes}",
    )
  }

  /**
   * Reproduces the stale build script: the Tooling API caches build-script evaluation on the live
   * [org.gradle.tooling.ProjectConnection], so an in-session edit to `build.gradle.kts` is not
   * observed by a follow-up build over the same connection — manifesting as `plugin.yml` (or here,
   * a marker file written from the script) holding the pre-edit value.
   *
   * `close()` drops the connection so the next build lazily reconnects and re-evaluates the script.
   * This test pins that contract end-to-end: after `close()`, the new script value IS observed.
   */
  @Test
  fun `close lets the next build observe edits to the build script`() {
    File(tempDir, "settings.gradle.kts").writeText("rootProject.name = \"scratch\"\n")
    val marker = File(tempDir, "build/script-marker.txt")

    fun writeBuildScript(value: String) {
      File(tempDir, "build.gradle.kts")
          .writeText(
              """
              plugins { java }
              val markerValue = "$value"
              tasks.register("propelMetadataFast") {
                doLast {
                  val out = file("build/script-marker.txt")
                  out.parentFile.mkdirs()
                  out.writeText(markerValue)
                }
              }
              """
                  .trimIndent(),
          )
    }

    writeBuildScript("v1")
    val bridge = newBridge()
    try {
      bridge.metadataFast()
      assertEquals("v1", marker.readText())

      writeBuildScript("v2")
      bridge.close()

      bridge.metadataFast()
      assertEquals(
          "v2",
          marker.readText(),
          "after close(), the fresh script evaluation must be visible — this is the HMR fix",
      )
    } finally {
      bridge.close()
    }
  }

  /** Runs [metadata][GradleBridge.metadata] on a thread of its own, until its task sleeps. */
  private fun startSleeping(bridge: GradleBridge, terminal: RecordingTerminal): Sleeping {
    File(tempDir, "settings.gradle.kts")
        .writeText("rootProject.name = \"scratch\"\ninclude(\"lib\")\n")
    File(tempDir, "lib").mkdirs()
    File(tempDir, "lib/build.gradle.kts").writeText("plugins { java }\n")
    File(tempDir, "build.gradle.kts")
        .writeText(
            """
            plugins { java }
            tasks.register("propelMetadata") {
              dependsOn(":lib:classes")
              doLast {
                file("started").writeText("")
                Thread.sleep(120_000)
              }
            }
            """
                .trimIndent()
        )
    val result = CompletableFuture<MetadataResult>()
    val thread = thread {
      try {
        result.complete(bridge.metadata())
      } catch (e: InterruptedException) {
        result.completeExceptionally(e)
      }
    }
    val deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(2)
    while (!File(tempDir, "started").exists()) {
      check(!result.isDone) { "${result.get()}: ${terminal.raw}" }
      check(System.nanoTime() < deadline) { "the build does not start: ${terminal.raw}" }
      Thread.sleep(50)
    }
    return Sleeping(thread, result)
  }

  private class Sleeping(val thread: Thread, val result: CompletableFuture<MetadataResult>)

  /** As Ctrl-C does it: without a cancel, the session would wait for the build to finish. */
  @Test
  fun `a build that is cancelled ends, and is no error`() {
    val terminal = RecordingTerminal()
    GradleBridge(tempDir, TerminalUI(terminal)).use { bridge ->
      bridge.cancel() // Without a build it does nothing.
      val build = startSleeping(bridge, terminal)

      bridge.cancel()

      assertEquals(MetadataResult.TaskFailed(), build.result.get(60, TimeUnit.SECONDS))
      assertEquals(emptyList<SiblingProject>(), bridge.siblings, "nobody waits to hear of them")
    }
    assertEquals(emptyList<String>(), terminal.writes)
  }

  /** Or the build would go on behind its back, and [GradleBridge.close] wait for it. */
  @Test
  fun `an interrupt cancels the build and is passed on`() {
    val terminal = RecordingTerminal()
    val closed = CompletableFuture<Unit>()
    GradleBridge(tempDir, TerminalUI(terminal)).also { bridge ->
      val build = startSleeping(bridge, terminal)

      build.thread.interrupt()

      val failure =
          assertThrows(ExecutionException::class.java) { build.result.get(60, TimeUnit.SECONDS) }
      assertTrue(failure.cause is InterruptedException, "$failure")
      assertEquals(emptyList<SiblingProject>(), bridge.siblings)
      thread {
        bridge.close()
        closed.complete(Unit)
      }
    }
    closed.get(60, TimeUnit.SECONDS)
    assertEquals(emptyList<String>(), terminal.writes)
  }
}
