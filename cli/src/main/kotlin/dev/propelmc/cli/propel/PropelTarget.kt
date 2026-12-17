package dev.propelmc.cli.propel

import java.net.URI
import java.net.URISyntaxException
import java.nio.file.Path

/** Where a Propel daemon answers. */
internal sealed interface PropelTarget {
  data class Tcp(val host: String, val port: Int) : PropelTarget {
    /** As `--host` takes it; an IPv6 address needs its brackets. */
    override fun toString(): String = "http://${if (':' in host) "[$host]" else host}:$port"
  }

  data class Unix(val socket: Path) : PropelTarget {
    override fun toString(): String = "unix:$socket"
  }

  companion object {
    private const val UNIX_SCHEME = "unix:"
    private const val HTTP_SCHEME = "http://"
    private const val MAX_PORT = 65_535

    /**
     * Reads what `propel --host` takes: `unix:PATH` or `http://HOST:PORT`. Throws
     * [InvalidPropelHostException] for anything else; Propel has no default port to fall back on.
     */
    fun parse(text: String): PropelTarget =
        when {
          text.startsWith(UNIX_SCHEME) && text.length > UNIX_SCHEME.length ->
              Unix(Path.of(text.removePrefix(UNIX_SCHEME)))
          text.startsWith(HTTP_SCHEME) ->
              parseAuthority(text.removePrefix(HTTP_SCHEME).trimEnd('/'))
          else -> null
        } ?: throw InvalidPropelHostException(text)

    private fun parseAuthority(authority: String): Tcp? {
      val host = authority.substringBeforeLast(':', "").removeSurrounding("[", "]")
      val port = authority.substringAfterLast(':').toIntOrNull()?.takeIf { it in 1..MAX_PORT }
      if (host.isEmpty() || '/' in host || port == null) return null
      return Tcp(host, port).takeIf { isUri(it.toString()) }
    }

    /** Java finds no host in some that others take, as one with an underscore. */
    private fun isUri(address: String) =
        try {
          URI(address).host != null
        } catch (_: URISyntaxException) {
          false
        }
  }
}

/** `PROPEL_HOST` names no daemon. The message is meant for the user. */
internal class InvalidPropelHostException(value: String) :
    PropelException("PROPEL_HOST is \"$value\": use unix:PATH or http://HOST:PORT")
