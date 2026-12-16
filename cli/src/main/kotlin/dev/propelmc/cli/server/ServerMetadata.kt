package dev.propelmc.cli.server

import com.google.gson.JsonObject
import dev.propelmc.cli.config.DevWorld
import java.security.SecureRandom
import java.util.HexFormat

/** What a server is told by Propel's metadata service. Mirror of what `MdsClient` reads there. */
internal object ServerMetadata {
  private const val TOKEN_BYTES = 32

  /** What a companion has to hear before it obeys. */
  fun newToken(): String =
      HexFormat.of().formatHex(ByteArray(TOKEN_BYTES).also(SecureRandom()::nextBytes))

  fun of(token: String, devWorld: DevWorld?) =
      JsonObject().apply {
        addProperty("dev_token", token)
        devWorld?.let { addProperty("dev_world", it.name) }
        addProperty("deploy_pending", true)
      }
}
