package dev.propelmc.cli.util

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Runs another program and waits for it, for as long as it may take. */
internal object Processes {
  /** What a command printed, and how it ended. */
  class Result(val exitCode: Int, val output: String, val errorOutput: String)

  /** [Result.exitCode] of a command that did not end in time, and was killed. */
  const val TIMED_OUT = -1

  /**
   * Runs [command] with no input and with the [variables] on top of its environment, and passes on
   * what it says on standard error as it says it. Its standard output is the answer. Throws an
   * [IOException] when it cannot be run.
   */
  fun run(
      command: List<String>,
      onLine: (String) -> Unit,
      timeoutMs: Long,
      variables: Map<String, String> = emptyMap(),
  ): Result {
    val process =
        ProcessBuilder(command)
            .redirectInput(ProcessBuilder.Redirect.from(NULL_DEVICE))
            .apply { environment() += variables }
            .start()
    val output = StringBuffer()
    val errors = StringBuffer()
    // A child of the command may hold its standard error open after it has ended: what comes then
    // is for nobody, as whoever listened has moved on.
    val ended = AtomicBoolean(false)
    val readers =
        listOf(
            reader(process.inputStream, "process-output") { output.append(it).append('\n') },
            reader(process.errorStream, "process-errors") {
              errors.append(it).append('\n')
              if (!ended.get()) onLine(it)
            },
        )
    try {
      if (!process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) {
        return Result(TIMED_OUT, "", "it did not finish within ${timeoutMs / MS_PER_S} s")
      }
      readers.forEach { it.join(OUTPUT_GRACE_MS) }
      return Result(process.exitValue(), output.toString(), errors.toString())
    } finally {
      ended.set(true)
      process.destroyForcibly()
    }
  }

  private fun reader(stream: InputStream, name: String, onLine: (String) -> Unit): Thread =
      Thread(
              {
                try {
                  stream.bufferedReader().forEachLine(onLine)
                } catch (_: IOException) {
                  // The process was killed.
                }
              },
              name,
          )
          .apply {
            isDaemon = true
            start()
          }

  private const val MS_PER_S = 1_000
  private const val OUTPUT_GRACE_MS = 1_000L
  private val NULL_DEVICE = File(if (Platform.isWindows) "NUL" else "/dev/null")
}
