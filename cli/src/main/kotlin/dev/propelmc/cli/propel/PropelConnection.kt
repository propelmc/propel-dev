package dev.propelmc.cli.propel

import com.google.gson.FieldNamingPolicy
import com.google.gson.GsonBuilder
import com.google.gson.JsonObject
import com.google.gson.JsonParseException
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/**
 * Finds the runtime and makes sure that it runs. **Mirrors `propel-engine connect --json` in
 * Propel's `docs/api-v1.md`**, which is the one way to learn where it is: on macOS and Windows it
 * lives in a VM that goes to sleep when nobody uses it, and `connect` wakes that, upgrades it and
 * copies its token out.
 *
 * What `connect` said, the endpoint and the token's file, is kept for as long as this lives, which
 * is a session. It is asked again only when that endpoint does not answer or refuses the token. The
 * token is read from its file for every client, and is in no message.
 *
 * Every client it hands out comes from a runtime that answered, speaks this API and has the
 * [required features][Features.REQUIRED]. `PROPEL_HOST` with `PROPEL_API_TOKEN` needs no runtime on
 * this machine ([PropelEnvironment.direct]).
 */
internal class PropelConnection(
    private val environment: PropelEnvironment = PropelEnvironment(),
    private val runCommand: (List<String>, (String) -> Unit) -> CommandResult = ::run,
    private val connect: (PropelTarget, String?) -> PropelClient = ::PropelClient,
) {
  /** What a command printed, and how it ended. */
  class CommandResult(val exitCode: Int, val output: String, val errorOutput: String)

  /** Where `connect` said the runtime is. */
  private class Endpoint(val target: PropelTarget, val tokenFile: Path?)

  @Volatile private var known: Endpoint? = null

  /**
   * A client for a runtime that has just answered. [onWaking] hears what the runtime says while it
   * starts, which can take many seconds.
   */
  fun open(onWaking: (String) -> Unit = {}): PropelClient {
    environment.direct()?.let { (target, token) ->
      return healthy(target, token)
    }
    known?.let { endpoint ->
      try {
        return healthy(endpoint)
      } catch (_: PropelUnreachableException) {
        // Gone, or somewhere else now: `connect` knows.
      } catch (e: PropelApiException) {
        // A runtime that was set up again has a new token, which `connect` copies.
        if (e.code != PropelApiException.UNAUTHORIZED) throw e
      }
      known = null
    }
    val endpoint = ask(onWaking)
    return healthy(endpoint).also { known = endpoint }
  }

  private fun healthy(endpoint: Endpoint): PropelClient =
      healthy(
          endpoint.target,
          environment.explicitToken() ?: endpoint.tokenFile?.let(environment::readToken),
      )

  private fun healthy(target: PropelTarget, token: String?): PropelClient {
    val client = connect(target, token)
    try {
      client.health().features().requireAll()
    } catch (@Suppress("TooGenericExceptionCaught") e: Exception) { // Rethrown: only to close.
      client.close()
      throw e
    }
    return client
  }

  /** Runs `connect`, which starts the runtime if it sleeps. */
  private fun ask(onWaking: (String) -> Unit): Endpoint {
    val engine = environment.engine() ?: throw PropelUnreachableException(NOT_INSTALLED)
    val info = infoOf(connect(engine.toString(), onWaking))
    if (info.running) info.features().requireAll()
    return endpointOf(info)
  }

  /** What `connect --json` printed, once it succeeded. */
  private fun connect(engine: String, onWaking: (String) -> Unit): String {
    val result =
        try {
          runCommand(listOf(engine, "connect", "--json")) {
            // The error at the end is for Propel Dev, the rest for the user.
            if (!it.trimStart().startsWith("{")) onWaking(it)
          }
        } catch (e: IOException) {
          throw PropelUnreachableException("Propel's runtime could not be run: ${e.message}", e)
        }
    if (result.exitCode != 0) throw failureOf(result)
    return result.output
  }

  private fun infoOf(output: String): ConnectInfo =
      try {
        gson.fromJson(output, ConnectInfo::class.java)
      } catch (e: JsonParseException) {
        throw PropelProtocolException("Propel's runtime said something unreadable: ${e.message}", e)
      } ?: throw PropelProtocolException("Propel's runtime did not say where it is")

  private fun endpointOf(info: ConnectInfo): Endpoint {
    if (info.api != API) {
      throw PropelProtocolException(
          "Propel's runtime speaks version ${info.api} of its API, Propel Dev speaks $API"
      )
    }
    val target =
        try {
          PropelTarget.parse(info.endpoint)
        } catch (e: InvalidPropelHostException) {
          throw PropelProtocolException("Propel's runtime named no endpoint: ${info.endpoint}", e)
        }
    return Endpoint(target, info.tokenFile?.let { Path.of(it) })
  }

  /** The error the runtime printed last, as the API would have answered it. */
  private fun failureOf(result: CommandResult): PropelException {
    val error =
        result.errorOutput
            .lines()
            .asReversed()
            .firstNotNullOfOrNull { line ->
              try {
                gson.fromJson(line.trim(), JsonObject::class.java)?.get("error")
              } catch (_: JsonParseException) {
                null
              }
            }
            ?.takeIf { it.isJsonObject }
            ?.asJsonObject
    val code = error?.get("code")?.takeIf { it.isJsonPrimitive }?.asString
    if (error == null || code == null) {
      return PropelUnreachableException(
          if (result.exitCode == TIMED_OUT) "Propel's runtime did not start: ${result.errorOutput}"
          else "Propel's runtime did not start (it exited with ${result.exitCode})"
      )
    }
    return PropelApiException(
        status = null,
        code = code,
        message =
            error.get("message")?.takeIf { it.isJsonPrimitive }?.asString
                ?: "Propel's runtime did not start",
        retryable = error.get("retryable")?.takeIf { it.isJsonPrimitive }?.asBoolean ?: false,
        details = error.get("details")?.takeIf { it.isJsonObject }?.asJsonObject,
    )
  }

  companion object {
    /** The version of the runtime's API that this build speaks. */
    const val API = 1

    const val NOT_INSTALLED = "Propel's runtime is not installed"

    private const val CONNECT_TIMEOUT_MS = 600_000L
    private val gson =
        GsonBuilder().setFieldNamingPolicy(FieldNamingPolicy.LOWER_CASE_WITH_UNDERSCORES).create()

    private fun run(command: List<String>, onLine: (String) -> Unit): CommandResult =
        run(command, onLine, CONNECT_TIMEOUT_MS)

    /**
     * Runs [command], and passes on what it says on standard error as it says it. Its standard
     * output is the answer.
     */
    internal fun run(
        command: List<String>,
        onLine: (String) -> Unit,
        timeoutMs: Long,
    ): CommandResult {
      val process =
          ProcessBuilder(command).redirectInput(ProcessBuilder.Redirect.from(NULL_DEVICE)).start()
      val output = StringBuffer()
      val errors = StringBuffer()
      val readers =
          listOf(
              reader(process.inputStream, "propel-connect-output") {
                output.append(it).append('\n')
              },
              reader(process.errorStream, "propel-connect-errors") {
                errors.append(it).append('\n')
                onLine(it)
              },
          )
      try {
        if (!process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) {
          return CommandResult(TIMED_OUT, "", "it did not finish within ${timeoutMs / MS_PER_S} s")
        }
        readers.forEach { it.join(OUTPUT_GRACE_MS) }
        return CommandResult(process.exitValue(), output.toString(), errors.toString())
      } finally {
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

    private const val TIMED_OUT = -1
    private const val MS_PER_S = 1_000
    private const val OUTPUT_GRACE_MS = 1_000L
    private val NULL_DEVICE =
        File(if (System.getProperty("os.name").startsWith("Windows")) "NUL" else "/dev/null")
  }
}
