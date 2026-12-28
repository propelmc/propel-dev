package dev.propelmc.cli.server

import com.google.gson.JsonObject
import java.security.SecureRandom
import java.util.HexFormat

/** What a server is told by Propel's metadata service. Mirror of what `MdsClient` reads there. */
internal object ServerMetadata {
  private const val TOKEN_BYTES = 32

  /** What a companion has to hear before it obeys. */
  fun newToken(): String =
      HexFormat.of().formatHex(ByteArray(TOKEN_BYTES).also(SecureRandom()::nextBytes))

  /** [isPending]: whether a build is on its way there, which whoever joins has to wait for. */
  fun of(token: String, devWorld: String?, isPending: Boolean = true) =
      JsonObject().apply {
        addProperty("dev_token", token)
        devWorld?.let { addProperty("dev_world", it) }
        addProperty("deploy_pending", isPending)
      }
}
