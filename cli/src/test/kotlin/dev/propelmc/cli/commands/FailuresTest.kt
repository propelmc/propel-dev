package dev.propelmc.cli.commands

import com.google.gson.JsonObject
import dev.propelmc.cli.config.PropelTomlException
import dev.propelmc.cli.config.UnsupportedRecipeException
import dev.propelmc.cli.propel.InvalidPropelHostException
import dev.propelmc.cli.propel.PropelApiException
import dev.propelmc.cli.propel.PropelProtocolException
import dev.propelmc.cli.propel.PropelTooOldException
import dev.propelmc.cli.propel.PropelUnreachableException
import dev.propelmc.cli.server.LocalInputException
import dev.propelmc.cli.session.ServerStartException
import dev.propelmc.cli.world.WorldException
import java.io.IOException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test

class FailuresTest {

  /** What the runtime says may name its own commands, which a user of Propel Dev does not have. */
  private val engineWords = "run 'propel-engine serve', or 'propel setup' / 'propel vm start'"

  private fun api(code: String, message: String = engineWords) =
      PropelApiException(503, code, message)

  private val dumpSpace = "space for a memory dump in /var/lib/propel/staging"

  private fun outOf(unit: String, resource: String) =
      PropelApiException(
          503,
          "capacity_exhausted",
          engineWords,
          details =
              JsonObject().apply {
                addProperty("unit", unit)
                addProperty("resource", resource)
              },
      )

  private fun failure(e: IOException, os: String = "Linux", verbose: Boolean = false) =
      failureOf(e, verbose, os).let { listOf(it.headline) + it.hints }

  @Test
  fun `a runtime that is too old is told to update`() {
    assertEquals(
        listOf("This Propel runtime is too old for Propel Dev", UPDATE),
        failure(PropelTooOldException(listOf("blobs"))),
    )
  }

  @Test
  fun `one that speaks another protocol, too`() {
    assertEquals(listOf("version 2", UPDATE), failure(PropelProtocolException("version 2")))
  }

  @Test
  fun `one that does not answer is for propel doctor, and one that is not there is to be installed`() {
    assertEquals(listOf("no answer", DOCTOR), failure(PropelUnreachableException("no answer")))
    assertEquals(
        listOf("not there", "Install it with 'propel install dev'"),
        failure(PropelUnreachableException("not there", isInstalled = false)),
    )
  }

  @Test
  fun `a download that failed is worth another try, but not one of what is not there`() {
    val message = "the download of https://example.org/a.jar failed"
    fun failed(retryable: Boolean) =
        failure(PropelApiException(null, "download_failed", message, retryable))
    assertEquals(listOf(message, "Try again. Is the network up?"), failed(retryable = true))
    assertEquals(listOf(message), failed(retryable = false))
  }

  @Test
  fun `each code about the runtime itself has the propel command that helps`() {
    val expected =
        mapOf(
            "daemon_unreachable" to listOf("The Propel runtime doesn't answer", DOCTOR),
            "unauthorized" to listOf("The Propel runtime doesn't answer", DOCTOR),
            "infra_kvm_entry_failed" to
                listOf("The Propel runtime could not start a server on this machine", DOCTOR),
            "env_unsupported" to listOf("The Propel runtime can't do this on this machine", DOCTOR),
            "version_mismatch" to
                listOf("The Propel runtime and Propel Dev don't fit together", UPDATE),
            "not_implemented" to listOf("This Propel runtime can't do this yet", UPDATE),
            "in_use" to listOf("Propel is still busy with it", "Try again once it is done"),
        )
    expected.forEach { (code, said) -> assertEquals(said, failure(api(code)), code) }
  }

  @Test
  fun `without memory, each system says where memory comes from`() {
    // It can't be written to the disk either, but RAM is what is short.
    val full = outOf("MiB", "build RAM (nor can the memory be staged on disk: $dumpSpace)")
    assertEquals(
        listOf(
            "Propel has no room for another server",
            "Stop other Propel servers, or run 'propel update': memory is then the whole Mac's",
        ),
        failure(full, "Mac OS X"),
    )
    assertEquals(
        "Stop other Propel servers, or give WSL more memory in %UserProfile%\\.wslconfig",
        failure(full, "Windows 11")[1],
    )
    assertEquals("Stop other Propel servers, or free memory on this machine", failure(full)[1])
  }

  @Test
  fun `without a server slot, more memory is no help`() {
    for (unit in listOf("slots", "instances")) {
      assertEquals(
          listOf("Propel has no room for another server", "Stop other Propel servers"),
          failure(outOf(unit, "network slots")),
          unit,
      )
    }
  }

  @Test
  fun `without disk space, it is the disk that needs some`() {
    val macs = "space for a memory dump in /Volumes/x/propel/snapshots"
    for ((os, space) in
        listOf("Mac OS X" to macs, "Windows 11" to dumpSpace, "Linux" to dumpSpace)) {
      assertEquals(
          listOf("Propel has no room for another server", "Free disk space on this machine"),
          failure(outOf("MiB", space), os),
          os,
      )
    }
    // The disk of the VM that a runtime before 0.4 has there.
    assertEquals(
        listOf(
            "Propel has no room for another server",
            "Free disk space in Propel's VM, or run 'propel update', which does without that VM",
        ),
        failure(outOf("MiB", dumpSpace), "Mac OS X"),
    )
  }

  @Test
  fun `an error about the user's own things keeps Propel's words`() {
    assertEquals(
        listOf("no such plugin"),
        failure(api("not_found", "no such plugin")),
    )
    assertEquals(listOf("disk full"), failure(IOException("disk full")))
    assertEquals(listOf("IOException"), failure(IOException()))
  }

  @Test
  fun `the runtime's own words reach the user only when asked for`() {
    listOf(
            "daemon_unreachable",
            "unauthorized",
            "infra_kvm_entry_failed",
            "env_unsupported",
            "version_mismatch",
            "not_implemented",
            "capacity_exhausted",
            "in_use",
        )
        .forEach { code ->
          val said = failure(api(code)).joinToString("\n")
          listOf("propel-engine", "propel setup", "propel vm").forEach {
            assertFalse(said.contains(it), "$code: $said")
          }
        }
    assertEquals(
        listOf("The Propel runtime doesn't answer", DOCTOR, "Propel said: $engineWords"),
        failure(api("daemon_unreachable"), verbose = true),
    )
  }

  @Test
  fun `verbose says what is missing, and nothing twice`() {
    assertEquals(
        "It lacks blobs, guest.renew_entropy",
        failure(PropelTooOldException(listOf("blobs", "guest.renew_entropy")), verbose = true)
            .last(),
    )
    assertEquals(listOf("disk full"), failure(IOException("disk full"), verbose = true))
  }

  @Test
  fun `each error has a code, with which exec ends as Propel Box would`() {
    val codes =
        mapOf(
            api("in_use") to "in_use",
            PropelUnreachableException("x") to "daemon_unreachable",
            PropelProtocolException("x") to "version_mismatch",
            PropelTooOldException(listOf("x")) to "version_mismatch",
            InvalidPropelHostException("x") to "invalid_argument",
            ServerStartException("x") to "boot_failed",
            PropelTomlException("propel.toml", listOf("x")) to "recipe_invalid",
            UnsupportedRecipeException("x") to "recipe_invalid",
            LocalInputException("x") to "recipe_invalid",
            WorldException("x") to "recipe_invalid",
            IOException("x") to "internal",
        )
    assertEquals(codes.values.toList(), codes.keys.map(::errorCodeOf))
  }
}
