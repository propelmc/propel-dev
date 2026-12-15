package dev.propelmc.cli.propel

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

/**
 * Where this machine's Propel is, found the way Propel's own CLI finds it. **Mirrors `client.rs`
 * and `ctx.rs` in Propel**: the same variables, the same files, in the same order.
 *
 * On macOS and Windows the daemon runs in a VM, so it is reached over TCP on the loopback, with a
 * token that Propel copies out of the VM. On Linux it is a Unix socket and needs none.
 */
internal class PropelEnvironment(
    private val env: (String) -> String? = System::getenv,
    private val osName: String = System.getProperty("os.name", ""),
    private val systemHome: Path = Path.of(LINUX_HOME),
) {
  private enum class Os {
    LINUX,
    MACOS,
    WINDOWS,
  }

  private val os =
      when {
        osName.startsWith("Windows", ignoreCase = true) -> Os.WINDOWS
        osName.startsWith("Mac", ignoreCase = true) -> Os.MACOS
        else -> Os.LINUX
      }

  /** The Propel executable. Propel sets `PROPEL_BIN` for the external commands it runs. */
  val propelBin: String
    get() = variable("PROPEL_BIN") ?: "propel"

  /** `PROPEL_HOST`, or null when this machine's own daemon is meant. */
  val explicitHost: String?
    get() = variable("PROPEL_HOST")

  fun target(): PropelTarget =
      explicitHost?.let(PropelTarget::parse)
          ?: if (os == Os.LINUX) {
            PropelTarget.Unix(Path.of(variable("PROPEL_RUN_DIR") ?: LINUX_RUN_DIR, SOCKET))
          } else PropelTarget.Tcp(LOOPBACK, API_PORT)

  /**
   * The API token, or null when there is none. The first file that can be read decides, even if it
   * is empty. Read it again after waking the daemon, which is when Propel copies it out of its VM.
   */
  fun token(): String? {
    variable("PROPEL_API_TOKEN")?.let(::clean)?.let {
      return it
    }
    val text =
        tokenFiles().firstNotNullOfOrNull { file ->
          try {
            Files.readString(file)
          } catch (_: IOException) {
            null
          }
        }
    return text?.let(::clean)
  }

  private fun tokenFiles(): List<Path> {
    val homes = listOfNotNull(propelHome(), home()?.resolve(".propel"), systemHome)
    return homes.map { it.resolve(TOKEN_FILE) }.distinct()
  }

  private fun propelHome(): Path? =
      variable("PROPEL_HOME")?.let(Path::of)
          ?: when (os) {
            Os.LINUX -> systemHome
            Os.MACOS -> home()?.resolve(".propel")
            Os.WINDOWS ->
                (variable("LOCALAPPDATA")?.let(Path::of)
                        ?: variable("USERPROFILE")?.let { Path.of(it, "AppData", "Local") })
                    ?.resolve("propel")
          }

  private fun home(): Path? = variable("HOME")?.let(Path::of)

  private fun variable(name: String): String? = env(name)?.takeIf { it.isNotEmpty() }

  /** Windows editors put a byte order mark in front of a file they save. */
  private fun clean(token: String): String? {
    val trimmed =
        token.trim { it.isWhitespace() || it == BYTE_ORDER_MARK }.takeIf { it.isNotEmpty() }
            ?: return null
    if (trimmed.any { it.code < MIN_HEADER_CHAR || it.code == DEL_CHAR }) {
      throw PropelProtocolException(
          "Propel API token contains a line break or control character; check your token file or " +
              "PROPEL_API_TOKEN"
      )
    }
    return trimmed
  }

  private companion object {
    const val LINUX_HOME = "/var/lib/propel"
    const val LINUX_RUN_DIR = "/run/propel"
    const val SOCKET = "propel.sock"
    const val TOKEN_FILE = "api-token"
    const val LOOPBACK = "127.0.0.1"
    const val API_PORT = 7171
    const val BYTE_ORDER_MARK = '﻿'
    const val MIN_HEADER_CHAR = 0x20
    const val DEL_CHAR = 0x7F
  }
}
