package dev.propelmc.cli.propel

import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Finds the daemon and makes sure that it runs. On macOS and Windows it lives in a VM that goes to
 * sleep when nobody uses it, and only Propel's own CLI knows how to start that VM. Any command that
 * needs the daemon does it, so this runs a harmless one, and then reads the token again, which the
 * CLI copies out of the VM.
 */
internal class PropelConnection(
    private val environment: PropelEnvironment = PropelEnvironment(),
    private val runCommand: (List<String>, (String) -> Unit) -> CommandResult = ::run,
    private val connect: (PropelTarget, String?) -> PropelClient = ::PropelClient,
) {
  /** What a command printed to standard error, and how it ended. */
  class CommandResult(val exitCode: Int, val errorOutput: String)

  /**
   * A client for a daemon that has just answered. [onWaking] hears what Propel says while it starts
   * its daemon, which can take many seconds.
   */
  fun open(onWaking: (String) -> Unit = {}): PropelClient {
    val target = environment.target()
    val failure =
        try {
          return healthy(target)
        } catch (e: PropelUnreachableException) {
          e
        } catch (e: PropelApiException) {
          // A daemon set up again has a new token, which the CLI copies as well.
          if (e.code != PropelApiException.UNAUTHORIZED) throw e
          e
        }
    wake(failure, onWaking)
    return healthy(target)
  }

  private fun healthy(target: PropelTarget): PropelClient {
    val client = connect(target, environment.token())
    try {
      client.health()
    } catch (@Suppress("TooGenericExceptionCaught") e: Exception) { // Rethrown: only to close.
      client.close()
      throw e
    }
    return client
  }

  private fun wake(failure: PropelException, onWaking: (String) -> Unit) {
    val host = environment.explicitHost?.let { listOf("--host", it) }.orEmpty()
    val command = listOf(environment.propelBin, "snapshots", "ls", "--json") + host
    val result =
        try {
          runCommand(command, onWaking)
        } catch (e: IOException) {
          e.addSuppressed(failure)
          throw PropelUnreachableException(
              "${failure.message}. Propel itself could not be run either: ${e.message}",
              e,
          )
        }
    if (result.exitCode != 0) {
      val reason = result.errorOutput.trim().ifEmpty { "it exited with ${result.exitCode}" }
      throw PropelUnreachableException("Propel could not start its daemon: $reason", failure)
    }
  }

  companion object {
    private const val WAKE_TIMEOUT_MS = 600_000L

    private fun run(command: List<String>, onLine: (String) -> Unit): CommandResult =
        run(command, onLine, WAKE_TIMEOUT_MS)

    /** Runs [command] and passes on what it says on standard error. Its output is not needed. */
    internal fun run(
        command: List<String>,
        onLine: (String) -> Unit,
        timeoutMs: Long,
    ): CommandResult {
      val process =
          ProcessBuilder(command)
              .redirectOutput(ProcessBuilder.Redirect.DISCARD)
              .redirectInput(ProcessBuilder.Redirect.from(NULL_DEVICE))
              .start()
      val lines = StringBuffer()
      val reader =
          Thread(
              {
                try {
                  process.errorStream.bufferedReader().forEachLine {
                    lines.append(it).append('\n')
                    onLine(it)
                  }
                } catch (_: IOException) {
                  // The process was killed below.
                }
              },
              "propel-wake-output",
          )
      reader.isDaemon = true
      reader.start()
      try {
        if (!process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) {
          return CommandResult(TIMED_OUT, "it did not finish within ${timeoutMs / MS_PER_S} s")
        }
        reader.join(OUTPUT_GRACE_MS)
        return CommandResult(process.exitValue(), lines.toString())
      } finally {
        process.destroyForcibly()
      }
    }

    private const val TIMED_OUT = -1
    private const val MS_PER_S = 1_000
    private const val OUTPUT_GRACE_MS = 1_000L
    private val NULL_DEVICE =
        File(if (System.getProperty("os.name").startsWith("Windows")) "NUL" else "/dev/null")
  }
}
