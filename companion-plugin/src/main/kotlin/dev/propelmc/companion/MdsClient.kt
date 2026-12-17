package dev.propelmc.companion

import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParseException
import java.io.IOException
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URI
import java.util.logging.Logger

/**
 * Reads what the CLI tells this server through Propel's metadata service, which answers inside the
 * guest only. That is how the session's token gets here: the base snapshot holds none, and Propel
 * delivers the metadata after a restore, before anybody can connect.
 *
 * Nothing announces a restore to the JVM: it goes on in the middle of whatever it did when the
 * snapshot was taken. So the metadata is read again whenever it matters, and its version, which
 * only ever grows, tells whether it is news. [onChange] hears of each new version once, before the
 * [refresh] that found it returns.
 */
class MdsClient(
    private val logger: Logger,
    private val onChange: (Metadata) -> Unit = {},
    private val baseUrl: String = BASE_URL,
    private val timeoutMs: Int = TIMEOUT_MS,
) {
  /** [version] is 0 while Propel has delivered nothing, as it is while the snapshot is built. */
  class Metadata(
      val version: Long,
      /** What the CLI has to present. Null refuses everybody. */
      val devToken: String?,
      /** The name of the world the session is played in. */
      val devWorld: String?,
      /** Whether a build is on its way that players have to wait for. */
      val deployPending: Boolean,
  ) {
    /** Without the token, so that no log line can carry it. */
    override fun toString() = "version $version, world $devWorld, deploy pending: $deployPending"
  }

  private val gson = Gson()

  /** What was read last. */
  @Volatile
  var current = Metadata(0, null, null, deployPending = false)
    private set

  /**
   * Reads the metadata again. Any thread but the server's own: it waits for an answer. Without one
   * the last known state stands, since metadata is replaced but never taken away.
   */
  @Synchronized
  fun refresh(): Metadata {
    val latest =
        try {
          fetch()
        } catch (e: IOException) {
          logger.fine("Propel's metadata service did not answer: ${e.message}")
          null
        } catch (e: JsonParseException) {
          logger.warning("Propel's metadata could not be read: ${e.message}")
          null
        }
    if (latest != null && latest.version > current.version) {
      current = latest
      onChange(latest)
    }
    return current
  }

  private fun fetch(): Metadata? {
    val url = URI.create("$baseUrl/v1/metadata").toURL()
    val connection = url.openConnection(Proxy.NO_PROXY) as HttpURLConnection
    connection.connectTimeout = timeoutMs
    connection.readTimeout = timeoutMs
    connection.useCaches = false
    try {
      if (connection.responseCode != HttpURLConnection.HTTP_OK) return null
      val version = connection.getHeaderField(VERSION_HEADER)?.toLongOrNull() ?: return null
      val body = connection.inputStream.use { it.readNBytes(MAX_BYTES) }.decodeToString()
      // Metadata can be any JSON; what isn't an object has none of these.
      val metadata = gson.fromJson(body, com.google.gson.JsonElement::class.java)
      val fields = metadata as? JsonObject ?: JsonObject()
      // Mirror of the names that the CLI's `ServerMetadata` has.
      return Metadata(
          version = version,
          devToken = fields.text("dev_token"),
          devWorld = fields.text("dev_world"),
          deployPending = fields.text("deploy_pending").toBoolean(),
      )
    } finally {
      connection.disconnect()
    }
  }

  private fun JsonObject.text(name: String): String? =
      get(name)?.takeIf { it.isJsonPrimitive }?.asString?.takeIf { it.isNotBlank() }

  companion object {
    const val BASE_URL = "http://127.0.0.1:7172"
    const val VERSION_HEADER = "Propel-Metadata-Version"

    /** It is on the loopback and holds its answer in memory. */
    private const val TIMEOUT_MS = 1_000

    /** Propel accepts no more than this. */
    private const val MAX_BYTES = 64 * 1024
  }
}
