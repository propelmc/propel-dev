package dev.propelmc.cli.ipc

import com.google.gson.annotations.SerializedName

/**
 * Asks the companion to load the dev world [worldName] from its directory, unloading the world it
 * has under that name first (`worldRefresh`). The files must be in place before this is sent: the
 * companion loads whatever is on disk.
 *
 * On a fresh server this comes strictly before the [LoadRequest]: the other way round, `onEnable`
 * captures `World` objects that the refresh then invalidates.
 */
internal data class WorldRefreshRequest(
    val requestId: String,
    val worldName: String,
    /**
     * How to generate the world when it has no files: the `server.properties` that say so. Null for
     * a world that has been pushed, whose files are then required. A push that went wrong must not
     * end in a new world.
     */
    val generation: Map<String, String>? = null,
)

/**
 * Asks the companion to load and unload a throwaway world (`worldWarmup`), so the JVM has compiled
 * the world-loading path before the first real refresh needs it. The base snapshot does the same
 * through the companion's console command.
 */
internal data class WorldWarmupRequest(val requestId: String)

/** Terminal outcome of a world operation. Mirror of the companion's `HostWorldOpStatus`. */
internal enum class WorldOpStatus {
  @SerializedName("ok") OK,
  @SerializedName("failed") FAILED,
}

/** Which world operation a [WorldReport] answers. Mirror of the companion's `HostWorldOp`. */
internal enum class WorldOp {
  @SerializedName("refresh") REFRESH,
  @SerializedName("warmup") WARMUP,
}

/**
 * The companion's answer to either world request (`worldReport`). [durationMs] is what the
 * operation cost inside the server; [reloaded] is true when a refresh replaced a loaded world.
 */
internal data class WorldReport(
    val requestId: String = "",
    val status: WorldOpStatus? = null,
    val op: WorldOp? = null,
    val worldName: String = "",
    val durationMs: Long = 0,
    val reloaded: Boolean = false,
    val message: String? = null,
)

/** Outcome of waiting for a [WorldReport]. */
internal sealed interface WorldWaitResult {
  data class Answered(val report: WorldReport) : WorldWaitResult

  object TimedOut : WorldWaitResult

  object ServerExited : WorldWaitResult
}
