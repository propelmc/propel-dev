package dev.propelmc.cli.ipc

import com.google.gson.annotations.SerializedName
import dev.propelmc.cli.sync.FileStamp

/**
 * Announces files for the server (`pushFiles`): the dev world [worldName], its players, the data of
 * [pluginName] and of those that start with it, the operators and the plugin's build. A bundle
 * follows as `chunk`s. Every root that the bundle has files for replaces the server's; the others
 * are left alone.
 *
 * This comes before the [WorldRefreshRequest] and the [LoadRequest] that use the files, and the
 * world's are refused once the world is loaded. Mirror of the companion's `HostPushFilesRequest`.
 */
internal data class PushFilesRequest(
    val requestId: String,
    val worldName: String,
    val pluginName: String,
)

/**
 * Asks for what has changed on the server (`pullDelta`). [manifest] is what the CLI has, by logical
 * path. The companion stops the plugin first, and saves the world and the players. Not so if the
 * server goes on [running]: then it only gives what is on the disk by now. Mirror of the
 * companion's `HostPullDeltaRequest`.
 */
internal data class PullDeltaRequest(
    val requestId: String,
    val worldName: String,
    val pluginName: String,
    val manifest: Map<String, FileStamp>,
    val running: Boolean = false,
)

/** Mirror of the companion's `HostTransferStatus`. */
internal enum class TransferStatus {
  @SerializedName("ok") OK,
  @SerializedName("failed") FAILED,
}

/** What the companion answers once it has made use of a bundle. */
internal interface BundleReport {
  val requestId: String
  val status: TransferStatus?
  val message: String?
}

/** The companion's answer to a push, once every file is in its place (`filesPushed`). */
internal data class FilesPushed(
    override val requestId: String = "",
    override val status: TransferStatus? = null,
    val files: Int = 0,
    val bytes: Long = 0,
    /** From the request to the last file in place, inside the server. */
    val durationMs: Long = 0,
    override val message: String? = null,
) : BundleReport

/**
 * The companion's answer to a pull (`filesDelta`). With [TransferStatus.OK] the chunks of a bundle
 * follow, with [changed] files and [deleted] deletions.
 */
internal data class FilesDelta(
    val requestId: String = "",
    val status: TransferStatus? = null,
    val changed: Int = 0,
    val deleted: Int = 0,
    /** What it took to save and to compare, inside the server. */
    val durationMs: Long = 0,
    /** Files left out because their names do not work on every system. */
    val skipped: List<String> = emptyList(),
    /** Plugins that changed their data in that server, which no other one will get. */
    val lost: List<String> = emptyList(),
    /** What has changed beside that, by its name in the server's directory. */
    val lostFiles: List<String> = emptyList(),
    val message: String? = null,
)

/** How a push or a pull ended. [T] is what it was for. */
internal sealed interface TransferResult<out T> {
  data class Ok<T>(val value: T) : TransferResult<T>

  /** Transfer or apply failed; [message] is meant for the user. */
  data class Failed(val message: String) : TransferResult<Nothing>

  object TimedOut : TransferResult<Nothing>

  object ServerExited : TransferResult<Nothing>
}
