package dev.propelmc.cli.propel

import com.google.gson.FieldNamingPolicy
import com.google.gson.GsonBuilder
import com.google.gson.JsonObject
import com.google.gson.JsonParseException
import dev.propelmc.cli.util.Processes
import java.io.IOException
import java.nio.file.Path

/**
 * Finds the runtime and makes sure that it runs. **Mirrors `propel-engine connect --json` in
 * `docs/api-v1.md` of `propelmc/engine`**, which is the one way to learn where it is: on Windows it
 * lives in a WSL distro, on macOS it is a program of the user's on a Unix socket. Both end when
 * nobody uses them, and `connect` starts and upgrades them, and on Windows copies the token out.
 *
 * What `connect` said, the endpoint and the token's file, is kept for as long as this lives, which
 * is a session. It is asked again only when that endpoint does not answer, is going down or refuses
 * the token ([PropelApiException.callsForConnect]). The token is read from its file for every
 * client, and is in no message.
 *
 * Every client it hands out comes from a runtime that answered, speaks this API and has the
 * [required features][Features.REQUIRED]. `PROPEL_HOST` with `PROPEL_API_TOKEN` needs no runtime on
 * this machine ([PropelEnvironment.direct]).
 */
internal class PropelConnection(
    private val environment: PropelEnvironment = PropelEnvironment(),
    private val runCommand: (List<String>, (String) -> Unit) -> Processes.Result =
        { command, onLine ->
          Processes.run(command, onLine, CONNECT_TIMEOUT_MS, environment.fromCommandLine)
        },
    private val connect: (PropelTarget, String?) -> PropelClient = ::PropelClient,
) {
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
        if (!e.callsForConnect) throw e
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
    val engine =
        environment.engine()
            ?: throw if (environment.explicitHost == null)
                PropelUnreachableException(NOT_INSTALLED, isInstalled = false)
            else
                PropelUnreachableException(
                    "The runtime at ${environment.explicitHost} wants its token in PROPEL_API_TOKEN"
                )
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
          throw PropelUnreachableException("The Propel runtime can't be run: ${e.message}", e)
        }
    if (result.exitCode != 0) throw failureOf(result)
    return result.output
  }

  private fun infoOf(output: String): ConnectInfo =
      try {
        gson.fromJson(output, ConnectInfo::class.java)
      } catch (e: JsonParseException) {
        throw PropelProtocolException(
            "The Propel runtime's answer isn't understood: ${e.message}",
            e,
        )
      } ?: throw PropelProtocolException("The Propel runtime didn't say where it is")

  private fun endpointOf(info: ConnectInfo): Endpoint {
    if (info.api.toString() != PropelClient.API_VERSION) {
      throw PropelProtocolException(
          "The Propel runtime speaks version ${info.api} of its API, " +
              "Propel Dev speaks ${PropelClient.API_VERSION}"
      )
    }
    val target =
        try {
          PropelTarget.parse(info.endpoint)
        } catch (e: InvalidPropelHostException) {
          throw PropelProtocolException("The Propel runtime named no endpoint: ${info.endpoint}", e)
        }
    return Endpoint(target, info.tokenFile?.let { Path.of(it) })
  }

  /** The error the runtime printed last, as the API would have answered it. */
  private fun failureOf(result: Processes.Result): PropelException {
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
    if (error?.get("code")?.isJsonPrimitive != true) {
      return PropelUnreachableException(
          if (result.exitCode == Processes.TIMED_OUT)
              "The Propel runtime didn't start: ${result.errorOutput}"
          else "The Propel runtime didn't start (it exited with ${result.exitCode})"
      )
    }
    return PropelClient.apiError(null, error, "The Propel runtime didn't start")
  }

  companion object {
    const val NOT_INSTALLED = "The Propel runtime isn't installed"

    private const val CONNECT_TIMEOUT_MS = 600_000L
    private val gson =
        GsonBuilder().setFieldNamingPolicy(FieldNamingPolicy.LOWER_CASE_WITH_UNDERSCORES).create()
  }
}
