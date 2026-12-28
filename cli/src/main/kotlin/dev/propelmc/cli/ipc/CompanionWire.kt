package dev.propelmc.cli.ipc

import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParseException
import dev.propelmc.cli.instant.RedefineCapability
import dev.propelmc.cli.sync.SyncPaths

/**
 * Wire codec for the CLI↔companion socket: NDJSON — one JSON object per line, UTF-8, discriminated
 * by a `type` field, where a line with a `payload` is followed by that many raw bytes (see
 * [FrameReader]). Mirror of the companion's codec; the modules share no code, so any shape change
 * here must land there too (and bump [PROTOCOL_VERSION]).
 *
 * CLI → companion: `hello` (auth handshake), `status` (build-state broadcast + save trigger),
 * `load` ([LoadRequest] + type tag), `instantSwap` ([InstantSwapRequest] — in-place patch),
 * `worldRefresh` ([WorldRefreshRequest] — secondary-world (re)load), `worldWarmup`
 * ([WorldWarmupRequest] — throwaway-world load-path warmup), `pushFiles` ([PushFilesRequest]) and
 * its `chunk`s, `installPlugins` ([InstallPluginsRequest]) with `chunk`s of its own, `pullDelta`
 * ([PullDeltaRequest]), `deployComplete` and `deployFailed` (let the players in who wait for this
 * build, or turn them away).
 *
 * Companion → CLI ([CompanionEvent]): `welcome` (handshake reply + server-state snapshot + the
 * JVM's redefine capability), `ready` (explicit server-readiness event — an established connection
 * proves the COMPANION is alive, not that the server is player-ready, so readiness is always a
 * streamed event and never inferred from the connection), `saveComplete`, `loadProgress` (streamed
 * load stages), `report` ([LoadReport]), `instantReport` ([InstantSwapReport]), `worldReport`
 * ([WorldReport]), `filesPushed` ([FilesPushed]), `pluginsInstalled` ([PluginsInstalled]),
 * `filesDelta` ([FilesDelta]) and its `chunk`s.
 */
internal object CompanionWire {
  /**
   * Version of the message schema, carried by the hello and the welcome and bumped on any change of
   * shape, so a base snapshot holding another companion fails the handshake with a reason instead
   * of misreading messages. Version 6 was the first over Propel's forwarded port. Version 7 adds
   * payloads, the transfer of files, the deploy signals and a refresh that generates a world.
   * Version 8 adds the data of the plugins that the developer's builds on. Version 9 adds the
   * installation of plugins into a running server, version 10 when each of those starts, and whose
   * changed data is not kept, version 11 the other plugins that do not run, version 13 those that
   * have data which is not kept, version 14 the files beside the worlds and `plugins/`, copies of a
   * running server, and how much memory it has left.
   */
  const val PROTOCOL_VERSION = 14

  const val STATE_SAVING = "saving"
  const val STATE_BUILDING = "building"
  const val STATE_READY = "ready"
  const val STATE_ERROR = "error"

  // Wire message `type` discriminators. Mirror of the companion's CompanionSocketServer tags; the
  // modules share no code, so a tag introduced on one side must be added on the other.
  private const val TYPE_HELLO = "hello"
  private const val TYPE_STATUS = "status"
  private const val TYPE_LOAD = "load"
  private const val TYPE_INSTANT_SWAP = "instantSwap"
  private const val TYPE_WORLD_REFRESH = "worldRefresh"
  private const val TYPE_WORLD_WARMUP = "worldWarmup"
  private const val TYPE_PUSH_FILES = "pushFiles"
  private const val TYPE_INSTALL_PLUGINS = "installPlugins"
  private const val TYPE_PULL_DELTA = "pullDelta"
  private const val TYPE_DEPLOY_COMPLETE = "deployComplete"
  private const val TYPE_DEPLOY_FAILED = "deployFailed"
  private const val TYPE_WELCOME = "welcome"
  private const val TYPE_READY = "ready"
  private const val TYPE_SAVE_COMPLETE = "saveComplete"
  private const val TYPE_LOAD_PROGRESS = "loadProgress"
  private const val TYPE_REPORT = "report"
  private const val TYPE_INSTANT_REPORT = "instantReport"
  private const val TYPE_WORLD_REPORT = "worldReport"
  private const val TYPE_FILES_PUSHED = "filesPushed"
  private const val TYPE_PLUGINS_INSTALLED = "pluginsInstalled"
  private const val TYPE_FILES_DELTA = "filesDelta"

  private val gson = Gson()

  fun encodeHello(token: String): String =
      JsonObject()
          .apply {
            addProperty("type", TYPE_HELLO)
            addProperty("token", token)
            addProperty("protocolVersion", PROTOCOL_VERSION)
          }
          .toString()

  fun encodeStatus(state: String, duration: String?, message: String?): String =
      JsonObject()
          .apply {
            addProperty("type", TYPE_STATUS)
            addProperty("state", state)
            duration?.let { addProperty("duration", it) }
            message?.let { addProperty("message", it) }
          }
          .toString()

  /** Encodes a [LoadRequest] as its plain JSON object plus the `load` type tag. */
  fun encodeLoad(request: LoadRequest): String = tagged(request, TYPE_LOAD)

  /** Encodes an [InstantSwapRequest] as its plain JSON object plus the `instantSwap` type tag. */
  fun encodeInstantSwap(request: InstantSwapRequest): String = tagged(request, TYPE_INSTANT_SWAP)

  /** Encodes a [WorldRefreshRequest] as its plain JSON object plus the `worldRefresh` type tag. */
  fun encodeWorldRefresh(request: WorldRefreshRequest): String = tagged(request, TYPE_WORLD_REFRESH)

  /** Encodes a [WorldWarmupRequest] as its plain JSON object plus the `worldWarmup` type tag. */
  fun encodeWorldWarmup(request: WorldWarmupRequest): String = tagged(request, TYPE_WORLD_WARMUP)

  fun encodePushFiles(request: PushFilesRequest): String = tagged(request, TYPE_PUSH_FILES)

  fun encodeInstallPlugins(request: InstallPluginsRequest): String =
      tagged(request, TYPE_INSTALL_PLUGINS)

  fun encodePullDelta(request: PullDeltaRequest): String = tagged(request, TYPE_PULL_DELTA)

  fun encodeDeployComplete(): String = signal(TYPE_DEPLOY_COMPLETE)

  fun encodeDeployFailed(): String = signal(TYPE_DEPLOY_FAILED)

  private fun signal(type: String) = JsonObject().apply { addProperty("type", type) }.toString()

  /** A request object serialized as its plain JSON shape plus the wire's `type` discriminator. */
  private fun tagged(payload: Any, type: String): String =
      gson.toJsonTree(payload).asJsonObject.apply { addProperty("type", type) }.toString()

  /**
   * Decodes one companion→CLI line. Returns null for unparseable lines and unknown types — the
   * reader logs-and-skips rather than dying, so a newer companion emitting an event this CLI
   * doesn't know can't break the session.
   */
  fun decode(line: String): CompanionEvent? = parse(line)?.let(::decode)

  /** The JSON object in [line], or null when it holds something else. */
  fun parse(line: String): JsonObject? =
      try {
        gson.fromJson(line, JsonObject::class.java)
      } catch (_: JsonParseException) {
        null
      }

  fun decode(obj: JsonObject): CompanionEvent? {
    return when (obj.str("type")) {
      TYPE_WELCOME ->
          CompanionEvent.Welcome(
              protocolVersion = obj.int("protocolVersion"),
              serverReady = obj.bool("serverReady"),
              capability = obj.capability("capability"),
              dependencies = obj.names("dependencies"),
          )
      TYPE_READY -> CompanionEvent.Ready
      TYPE_SAVE_COMPLETE -> CompanionEvent.SaveComplete
      TYPE_LOAD_PROGRESS ->
          CompanionEvent.LoadProgress(
              requestId = obj.str("requestId") ?: "",
              stage = obj.str("stage") ?: "",
          )
      TYPE_REPORT -> obj.decodeAs<LoadReport> { CompanionEvent.Report(it) }
      TYPE_INSTANT_REPORT -> obj.decodeAs<InstantSwapReport> { CompanionEvent.InstantReport(it) }
      TYPE_WORLD_REPORT -> obj.decodeAs<WorldReport> { CompanionEvent.WorldOpReport(it) }
      TYPE_FILES_PUSHED -> obj.decodeAs<FilesPushed> { CompanionEvent.PushReport(it) }
      TYPE_PLUGINS_INSTALLED -> obj.decodeAs<PluginsInstalled> { CompanionEvent.InstallReport(it) }
      TYPE_FILES_DELTA -> obj.decodeAs<FilesDelta> { CompanionEvent.Delta(it) }
      else -> null
    }
  }

  /** Deserializes the object as [T] and wraps it, or null on a shape Gson refuses. */
  private inline fun <reified T> JsonObject.decodeAs(wrap: (T) -> CompanionEvent): CompanionEvent? =
      try {
        wrap(gson.fromJson(this, T::class.java))
      } catch (_: JsonParseException) {
        null
      }

  // Typed accessors over a possibly-absent, possibly-wrong-typed field. A companion one version
  // ahead or behind must degrade to the default rather than throw — the reader logs and skips, so
  // an exception here would take down a session over a field it doesn't even use.
  private fun JsonObject.str(name: String): String? =
      get(name)?.takeIf { it.isJsonPrimitive }?.asString

  private fun JsonObject.int(name: String, default: Int = 0): Int =
      get(name)?.takeIf { it.isJsonPrimitive }?.asInt ?: default

  private fun JsonObject.bool(name: String, default: Boolean = false): Boolean =
      get(name)?.takeIf { it.isJsonPrimitive }?.asBoolean ?: default

  /** The strings in an array that can each be the name of one directory. */
  private fun JsonObject.names(name: String): List<String> =
      (get(name)?.takeIf { it.isJsonArray }?.asJsonArray ?: JsonArray())
          .filter { it.isJsonPrimitive }
          .map { it.asString }
          .filter(SyncPaths::isName)

  /**
   * The redefine capability enum, or [RedefineCapability.NONE] for an absent/unknown value — a
   * companion advertising a tier this CLI doesn't know degrades to "can't patch", never to a tier
   * it can't honour.
   */
  private fun JsonObject.capability(name: String): RedefineCapability =
      get(name)
          ?.takeIf { it.isJsonPrimitive }
          ?.let { runCatching { gson.fromJson(it, RedefineCapability::class.java) }.getOrNull() }
          ?: RedefineCapability.NONE
}

/** One decoded companion→CLI message. See [CompanionWire] for the full wire contract. */
internal sealed interface CompanionEvent {
  /**
   * Handshake reply. [serverReady] snapshots whether `ServerLoadEvent` already fired — the CLI may
   * be reconnecting to a long-running server. [capability] is the live JVM's redefine tier — a
   * property of the running server process, so per-connection is exactly per-JVM. [dependencies]
   * are the plugins whose data is to be kept, with the developer's plugin's.
   */
  data class Welcome(
      val protocolVersion: Int,
      val serverReady: Boolean,
      val capability: RedefineCapability = RedefineCapability.NONE,
      val dependencies: List<String> = emptyList(),
  ) : CompanionEvent

  /** The server finished full startup (`ServerLoadEvent`). */
  object Ready : CompanionEvent

  /** The companion finished the world save requested by a `saving` status. */
  object SaveComplete : CompanionEvent

  /** Streamed load stage (`loading` today). */
  data class LoadProgress(val requestId: String, val stage: String) : CompanionEvent

  /** Terminal answer to a `load` request. */
  data class Report(val report: LoadReport) : CompanionEvent

  /** Terminal answer to an `instantSwap` request. */
  data class InstantReport(val report: InstantSwapReport) : CompanionEvent

  /** Terminal answer to a `worldRefresh` or `worldWarmup` request. */
  data class WorldOpReport(val report: WorldReport) : CompanionEvent

  /** Terminal answer to a `pushFiles` request. */
  data class PushReport(val report: FilesPushed) : CompanionEvent

  /** Terminal answer to an `installPlugins` request. */
  data class InstallReport(val report: PluginsInstalled) : CompanionEvent

  /** Answer to a `pullDelta` request; unless it failed, the chunks of a bundle follow. */
  data class Delta(val header: FilesDelta) : CompanionEvent
}
