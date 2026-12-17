package dev.propelmc.cli

import com.google.gson.JsonParser
import dev.propelmc.cli.propel.PropelClient
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.DisabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir

/**
 * `scripts/module-manifest.sh`, which writes the `module.json` that `propel install dev` reads
 * (`ModuleManifest` in `src/manifest.rs` of `propelmc/propel`), and says which engine API this
 * build speaks.
 */
@DisabledOnOs(OS.WINDOWS, disabledReason = "release.yml runs it in bash")
class ModuleManifestTest {
  @TempDir lateinit var dir: Path

  private val script = File("../scripts/module-manifest.sh").canonicalFile

  private class Ran(val exitCode: Int, val errors: String)

  private fun run(version: String): Ran {
    val process =
        ProcessBuilder("bash", script.path, dir.toString(), version)
            .redirectOutput(ProcessBuilder.Redirect.DISCARD)
            .start()
    val errors = process.errorStream.bufferedReader().readText()
    assertTrue(process.waitFor(30, TimeUnit.SECONDS))
    return Ran(process.exitValue(), errors)
  }

  private fun archives(version: String, vararg targets: String = TARGETS) =
      targets.associateWith { target ->
        val ext = if ("windows" in target) "zip" else "tar.gz"
        dir.resolve("propel-dev-$version-$target.$ext").also { Files.writeString(it, target) }
      }

  private fun sha256(file: Path) =
      MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file)).joinToString("") {
        "%02x".format(it)
      }

  @Test
  fun `module json is what propel reads, for every target, and speaks this build's API`() {
    val archives = archives("1.2.3")

    assertEquals(0, run("1.2.3").exitCode)

    val manifest = JsonParser.parseString(Files.readString(dir.resolve("module.json"))).asJsonObject
    assertEquals(1, manifest.get("schema_version").asInt)
    assertEquals("dev", manifest.get("name").asString)
    assertEquals("1.2.3", manifest.get("version").asString)
    assertEquals("bin/propel-dev", manifest.get("entry").asString)
    assertTrue(manifest.get("doctor").asBoolean)
    assertEquals(PropelClient.API_VERSION, manifest.getAsJsonObject("engine").get("api").asString)
    val targets = manifest.getAsJsonObject("targets")
    assertEquals(TARGETS.toSet(), targets.keySet())
    for ((target, file) in archives) {
      val row = targets.getAsJsonObject(target)
      assertEquals(file.fileName.toString(), row.get("file").asString)
      assertEquals(sha256(file), row.get("sha256").asString)
      assertEquals("windows" in target, row.has("entry"), target)
    }
    assertEquals("bin/propel-dev.cmd", targets.getAsJsonObject(WINDOWS).get("entry").asString)

    val sums = Files.readAllLines(dir.resolve("SHA256SUMS"))
    assertEquals(archives.values.map { "${sha256(it)}  ${it.fileName}" }.sorted(), sums.sorted())
  }

  @Test
  fun `a missing archive, one of another target, or a tag for a version fails`() {
    archives("1.2.3", *TARGETS.drop(1).toTypedArray())
    val missing = run("1.2.3")
    assertEquals(1, missing.exitCode)
    assertTrue("is missing" in missing.errors, missing.errors)

    archives("1.2.3")
    archives("1.2.3", "riscv64-unknown-linux-gnu")
    val other = run("1.2.3")
    assertEquals(1, other.exitCode)
    assertTrue("of no target" in other.errors, other.errors)
    assertFalse(Files.exists(dir.resolve("module.json")))

    assertEquals(2, run("v1.2.3").exitCode)
  }

  private companion object {
    const val WINDOWS = "x86_64-pc-windows-msvc"
    val TARGETS =
        arrayOf(
            "aarch64-apple-darwin",
            "aarch64-unknown-linux-gnu",
            WINDOWS,
            "x86_64-unknown-linux-gnu",
        )
  }
}
