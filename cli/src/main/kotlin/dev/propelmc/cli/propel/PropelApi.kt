package dev.propelmc.cli.propel

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import dev.propelmc.cli.config.PluginSource

/*
 * The parts of Propel's HTTP API v1 that a dev session uses, as `docs/api-v1.md` of `propelmc/engine` has
 * them. Field names become snake_case on the wire. Propel may add fields to an answer, so what is
 * not listed here is ignored, and every field has a default; it refuses unknown ones in a request.
 */

/** `GET /v1/health`. */
internal data class Health(
    val status: String = "",
    val version: String = "",
    val buildId: String = "",
    val api: Int = 0,
    val backend: String = "",
    val instances: Int = 0,
    val maxInstances: Int = 0,
    /** What it offers ([Features]); none from a runtime that predates the field. */
    val features: List<String>? = null,
) {
  fun features() = Features(features.orEmpty())
}

/**
 * `propel-engine connect --json`, which says where the runtime answers and starts it if it sleeps.
 * The token is never in it: [tokenFile] has it, and is read for each connection.
 */
internal data class ConnectInfo(
    val api: Int = 0,
    val running: Boolean = false,
    /** `unix:PATH` or `http://HOST:PORT`. */
    val endpoint: String = "",
    /** Null for a Unix socket, and where `PROPEL_API_TOKEN` has the token. */
    val tokenFile: String? = null,
    val engine: EngineVersion? = null,
    val backend: String? = null,
    val features: List<String>? = null,
) {
  fun features() = Features(features.orEmpty())
}

/** The runtime's version and build. */
internal data class EngineVersion(val version: String = "", val buildId: String = "")

/** `POST /v1/blobs`. */
internal data class StoredBlob(val sha256: String = "", val bytes: Long = 0)

/** `POST /v1/plugins/resolve`. */
internal class ResolvePluginsRequest(
    /** A recipe's `server.type`, which decides which versions fit. */
    val serverType: String,
    /** Each a [String] (`modrinth:<project>@<version>`) or a [PluginAddress]. */
    val plugins: List<Any>,
    /** The text of a `propel.lock`. What it pins is taken as pinned. */
    val lock: String? = null,
) {
  companion object {
    fun of(serverType: String, plugins: List<PluginSource.Remote>, lock: String? = null) =
        ResolvePluginsRequest(
            serverType,
            plugins.map {
              when (it) {
                is PluginSource.Modrinth -> "modrinth:${it.project}@${it.version}"
                is PluginSource.Url -> PluginAddress(it.url, it.sha256)
              }
            },
            lock,
        )
  }
}

internal class PluginAddress(val url: String, val sha256: String)

internal data class ResolvedPlugins(val plugins: List<ResolvedPlugin> = emptyList())

/** A plugin's jar, which Propel has in its store. */
internal data class ResolvedPlugin(
    /** What a build installs it as in `plugins/`. */
    val filename: String = "",
    /** `sha256:<hex>`. */
    val sha256: String = "",
    val bytes: Long = 0,
) {
  /** The digest alone, as the calls about blobs take it. */
  val digest: String
    get() = sha256.removePrefix("sha256:")

  /** Whether both are what Propel promises: a plain file name, and a digest. */
  val isSound: Boolean
    get() = JAR_NAME.matches(filename) && Blob.isDigest(digest)

  private companion object {
    val JAR_NAME = Regex("""[^./\\:\p{Cntrl}][^/\\:\p{Cntrl}]*\.jar""", RegexOption.IGNORE_CASE)
  }
}

/** `POST /v1/snapshots`. Not a data class: printing one would print a whole recipe. */
internal class CreateSnapshotRequest(
    /** The text of a `propel.toml`. */
    val recipe: String,
    val name: String? = null,
    /** The text of a `propel.lock`, whose versions the build keeps to. */
    val lock: String? = null,
    /** Whether to fail rather than resolve something [lock] does not have. */
    val locked: Boolean = false,
    /** What Propel calls the recipe in its messages. */
    val origin: String? = null,
    val inputs: UploadedInputs? = null,
    /** Whether to build another one even if an identical one is there. Null is no. */
    val force: Boolean? = null,
) {
  /** The same, to go by [name]. */
  fun named(name: String, force: Boolean? = null) =
      CreateSnapshotRequest(recipe, name, lock, locked, origin, inputs, force)
}

/** The digests of the recipe's local inputs, each by its index in the recipe. */
internal data class UploadedInputs(
    val plugins: Map<Int, List<UploadedFile>> = emptyMap(),
    val mods: Map<Int, List<UploadedFile>> = emptyMap(),
    val files: Map<Int, String> = emptyMap(),
    val world: String? = null,
    val serverJar: String? = null,
)

internal data class UploadedFile(val name: String, val sha256: String)

/** One line of a build's stream before its result. */
internal data class BuildProgress(
    val phase: String = "",
    /** Null when Propel only says that the phase is still going. */
    val msg: String? = null,
)

internal data class Snapshot(
    val id: String = "",
    val name: String? = null,
    /** Whether an identical one was there already, so that nothing was built. */
    val cached: Boolean = false,
    /** The `propel.lock` it was built from. */
    val lock: JsonObject? = null,
    val createdAt: String = "",
    val expiresAt: String? = null,
    /** Whether a server can be restored from it, which one that expired or is stale cannot. */
    val eligible: Boolean = false,
    val guest: Guest = Guest(),
    val fingerprint: Fingerprint = Fingerprint(),
    val stats: Stats = Stats(),
    val warmupJoin: WarmupJoin? = null,
) {
  /**
   * For the user, when Propel could log no test player in before it took this snapshot, and has
   * made it all the same. A checkpoint has that of the snapshot its server is from.
   */
  val joinWarning: String?
    get() = warmupJoin?.warning

  /** Whether it lacks the test player, and Propel has not tried it for this very request. */
  val mayGetJoin: Boolean
    get() = warmupJoin?.reason != null && (cached || !warmupJoin.wasTried)

  /** [reason] is there when no test player was in, and [detail] is then what went wrong. */
  data class WarmupJoin(val reason: String? = null, val detail: String? = null) {
    /** Not when it had failed in an earlier build. A reason that is not known here is a failure. */
    val wasTried: Boolean
      get() = reason != "failed_before"

    val warning: String?
      get() {
        if (reason == null) return null
        val what =
            if (wasTried) "No test player could log in before the snapshot was taken"
            else "No test player was in before the snapshot was taken, as none could log in earlier"
        // Partly in the server's words, and so in those of any plugin.
        val why = detail?.filterNot(Char::isISOControl)?.let { ": $it" }.orEmpty()
        return "$what, so the first player on each server waits longer$why"
      }
  }

  data class Guest(val server: Server = Server())

  /** The server as it came out: [build] is there also where the recipe named none. */
  data class Server(
      val type: String = "",
      val version: String = "",
      val build: Long? = null,
      val loader: String? = null,
  )

  data class Fingerprint(val memoryMib: Long = 0, val vcpus: Long = 0)

  /** [snapshotLogOffset]: where in its log the snapshot was taken. */
  data class Stats(val snapshotLogOffset: Long? = null)
}

/** `POST /v1/instances/{id}/checkpoint`. */
internal data class Checkpoint(
    val snapshot: Snapshot = Snapshot(),
    /** The same server, which goes on from [snapshot] under a new id. Its metadata stays. */
    val instance: Instance = Instance(),
)

/** `POST /v1/instances`. Not a data class: [metadata] holds the session's token. */
internal class SpawnRequest(
    val snapshot: String,
    val name: String? = null,
    /** Served to the guest by its metadata service. */
    val metadata: JsonElement? = null,
    /** How long to wait for the server to answer. */
    val timeoutMs: Long = DEFAULT_READY_TIMEOUT_MS,
    /** How long to wait for room on the host before failing with `capacity_exhausted`. */
    val waitCapacityMs: Long = 0,
    /** Whether to end a server that still has [name]. Otherwise it is in the way. */
    val replace: Boolean = false,
) {
  companion object {
    const val DEFAULT_READY_TIMEOUT_MS = 30_000L
  }
}

internal data class Instance(
    val id: String = "",
    val name: String? = null,
    val snapshot: String = "",
    val state: String = "",
    val ports: List<InstancePort> = emptyList(),
    val timingsMs: Map<String, Double> = emptyMap(),
    /** Where the log goes on after the restore. */
    val logOffset: Long? = null,
    /** The players that a reset could not hand over, if there were any. */
    val cutOff: CutOff? = null,
) {
  /** Whether the server is there, or about to be. An instance that crashed is listed as well. */
  val isUp: Boolean
    get() = state in UP

  /** The address on this machine that reaches [guestPort], or null when it isn't forwarded. */
  fun forwarded(guestPort: Long): HostAddress? =
      ports.firstOrNull { it.guest.toLong() == guestPort }?.address

  data class CutOff(val players: Int = 0, val why: String = "") {
    /** For the user. */
    val message: String
      get() {
        val who = if (players == 1) "1 player was" else "$players players were"
        return "$who disconnected and can join again: ${why.filterNot(Char::isISOControl)}"
      }
  }

  companion object {
    private val UP = setOf("starting", "ready")
  }
}

internal data class InstancePort(
    val guest: Int = 0,
    val role: String? = null,
    /** `address:port` on the daemon's host. */
    val host: String? = null,
) {
  /** [host], if there is one. */
  val address: HostAddress?
    get() = host?.let(HostAddress::parse)
}

internal data class HostAddress(val host: String, val port: Int) {
  override fun toString() = if (':' in host) "[$host]:$port" else "$host:$port"

  companion object {
    fun parse(text: String): HostAddress? {
      val host = text.substringBeforeLast(':', "").removeSurrounding("[", "]")
      val port = text.substringAfterLast(':').toIntOrNull()
      return if (host.isEmpty() || port == null) null else HostAddress(host, port)
    }
  }
}

/** `POST /v1/instances/{id}/exec` for the console. */
internal data class ExecRequest(
    val line: String,
    /** A regular expression in the syntax of Rust's `regex`, or null to take what comes. */
    val expect: String?,
    val timeoutMs: Long,
)

/** What the server logged since, without its colours. A match is the last of [lines]. */
internal data class ExecResult(
    val matched: Boolean = false,
    val lines: List<String> = emptyList(),
    /** Where the log goes on after them. */
    val offsetTo: Long? = null,
)

/** A line of the server's log. */
internal data class LogLine(
    val offset: Long = 0,
    /** Where the next line starts, to go on from after a lost connection. */
    val next: Long = 0,
    val text: String = "",
)
