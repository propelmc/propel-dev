package dev.propelmc.cli.propel

import dev.propelmc.cli.util.Platform
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap

/**
 * What Propel Dev takes from its environment. `propel` runs `propel dev …` as `propel-dev …` with
 * these set, and removes those it has no value for (**mirrors `HANDOFF_VARS` in `dispatch.rs` of
 * `propelmc/propel`**):
 *
 * | Variable         |                                                                  |
 * |------------------|------------------------------------------------------------------|
 * | `PROPEL_BIN`     | `propel` itself                                                  |
 * | `PROPEL_ENGINE`  | the runtime's program, which [PropelConnection] asks where it is |
 * | `PROPEL_HOME`    | `propel`'s directory, where Propel Dev keeps its cache too       |
 * | `PROPEL_HOST`    | `--host`: a runtime elsewhere                                    |
 * | `PROPEL_JSON`    | `--json`: `--doctor` and `exec` answer in JSON                   |
 * | `PROPEL_QUIET`   | `--quiet`: no header, nor what only decorates (`TerminalUI`)     |
 * | `PROPEL_VERBOSE` | how many `-v`: the runtime's own words below an error            |
 *
 * The last four are also options of every command, which [set] them here, so that there is one
 * place to look at. Empty and `0` mean no.
 *
 * Run on its own, Propel Dev finds `propel-engine` on the `PATH`. Where the runtime answers, and
 * with which token, is only the runtime's to say ([PropelConnection]), unless `PROPEL_HOST` says it
 * and `PROPEL_API_TOKEN` has the token, as in CI or for a runtime on another machine ([direct]).
 */
internal class PropelEnvironment(
    private val env: (String) -> String? = System::getenv,
    osName: String = System.getProperty("os.name", ""),
    private val isExecutable: (Path) -> Boolean = {
      Files.isRegularFile(it) && Files.isExecutable(it)
    },
    private val userHome: String? = System.getProperty("user.home"),
) {
  private val isWindows = osName.startsWith("Windows", ignoreCase = true)
  private val asked = ConcurrentHashMap<String, String>()

  /** What the command line says, by the name of the variable that it wins over. */
  val fromCommandLine: Map<String, String>
    get() = asked

  fun set(name: String, value: String) {
    asked[name] = value
  }

  /** `PROPEL_HOST`, or null when this machine's own runtime is meant. */
  val explicitHost: String?
    get() = variable(HOST)

  /** Whether `--json` was asked for. */
  val json: Boolean
    get() = isSet(JSON)

  val quiet: Boolean
    get() = isSet(QUIET)

  /** How many `-v`; 0 without. */
  val verbose: Int
    get() = variable(VERBOSE)?.toIntOrNull()?.coerceAtLeast(0) ?: 0

  /**
   * The runtime's program: `PROPEL_ENGINE`, else the first `propel-engine` in an absolute directory
   * of the `PATH` ([Platform.onPath]); null when there is none.
   */
  fun engine(): Path? {
    variable("PROPEL_ENGINE")?.let {
      return Platform.pathOf(it)
    }
    val name = if (isWindows) "$ENGINE.exe" else ENGINE
    return Platform.onPath(variable("PATH"), name, isWindows).firstOrNull(isExecutable)
  }

  /**
   * `propel`'s directory: `PROPEL_HOME`, else where `propel` has it, `%LOCALAPPDATA%\propel` on
   * Windows and `~/.propel` elsewhere. Null without a home.
   */
  fun home(): Path? =
      variable("PROPEL_HOME")?.let(Platform::pathOf)
          ?: if (isWindows) variable("LOCALAPPDATA")?.let(Platform::pathOf)?.resolve("propel")
          else userHome?.let(Platform::pathOf)?.resolve(".propel")

  /** `PROPEL_API_TOKEN`, or null without one. */
  fun explicitToken(): String? = variable("PROPEL_API_TOKEN")?.let(::clean)

  /**
   * Where the runtime answers, and its token, when the environment says so: a `PROPEL_HOST` that is
   * a socket, or one with `PROPEL_API_TOKEN`. Null when the runtime is to be asked. Throws an
   * [InvalidPropelHostException] for a `PROPEL_HOST` that names nothing.
   */
  fun direct(): Pair<PropelTarget, String?>? {
    val target = explicitHost?.let(PropelTarget::parse) ?: return null
    val token = explicitToken()
    return if (target is PropelTarget.Unix || token != null) target to token else null
  }

  /**
   * The token in [file], which the runtime keeps up to date; null when it is empty. Read for each
   * connection, as a runtime that was set up again has another. The message of a failure names the
   * file, never what is in it.
   */
  fun readToken(file: Path): String? =
      try {
        clean(Files.readString(file))
      } catch (e: IOException) {
        throw PropelUnreachableException(
            "Propel's token cannot be read from $file: ${e.javaClass.simpleName}",
            e,
        )
      }

  /** Null also for one that is empty. */
  fun variable(name: String): String? = (asked[name] ?: env(name))?.takeIf { it.isNotEmpty() }

  private fun isSet(name: String) = variable(name).let { it != null && it != "0" }

  /** Windows editors put a byte order mark in front of a file they save. */
  private fun clean(token: String): String? {
    val trimmed =
        token.trim { it.isWhitespace() || it == BYTE_ORDER_MARK }.takeIf { it.isNotEmpty() }
            ?: return null
    if (trimmed.any { it.code < MIN_HEADER_CHAR || it.code == DEL_CHAR }) {
      // Unreachable, as no runtime takes it: `propel doctor` is what helps, not an update.
      throw PropelUnreachableException(
          "Propel's API token contains a line break or control character; check its token file " +
              "or PROPEL_API_TOKEN"
      )
    }
    return trimmed
  }

  companion object {
    const val HOST = "PROPEL_HOST"
    const val JSON = "PROPEL_JSON"
    const val QUIET = "PROPEL_QUIET"
    const val VERBOSE = "PROPEL_VERBOSE"

    private const val ENGINE = "propel-engine"
    private const val BYTE_ORDER_MARK = '\uFEFF'
    private const val MIN_HEADER_CHAR = 0x20
    private const val DEL_CHAR = 0x7F
  }
}
