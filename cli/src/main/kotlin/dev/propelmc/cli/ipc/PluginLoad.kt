package dev.propelmc.cli.ipc

import com.google.gson.annotations.SerializedName
import java.util.UUID

/** A fresh id for one request: the companion echoes it, and the waiters drop any other. */
internal fun newRequestId(): String = UUID.randomUUID().toString()

/**
 * Asks the companion to load the plugin (`load`). A server loads one build in its life: the next
 * one goes into a fresh server. Every path is a path inside the guest.
 *
 * With [classesDirs] the build directories are loaded, otherwise the jar. Without a [jarPath]
 * nothing is: the server has the plugin already ([ofServer]), and the answer is whether it runs.
 * Mirror of the companion's `HostLoadRequest`; the modules share no code, so a change lands on both
 * sides and bumps [CompanionWire.PROTOCOL_VERSION].
 */
internal data class LoadRequest(
    val requestId: String,
    val jarPath: String,
    val pluginName: String,
    val classesDirs: List<String> = emptyList(),
    val resourcesDir: String = "",
    val runtimeClasspath: List<String> = emptyList(),
    /** Whose classes the agent has to record for a patch, every one's if there are none. */
    val recordedPackages: List<String> = emptyList(),
) {
  companion object {
    /** Asks after a plugin that the server loads itself, as it starts. */
    fun ofServer(pluginName: String) =
        LoadRequest(requestId = newRequestId(), jarPath = "", pluginName = pluginName)
  }
}

/** Terminal load outcome. A value this CLI does not know decodes to null, which is a failure. */
internal enum class LoadStatus {
  @SerializedName("ok") OK,
  @SerializedName("failed") FAILED,
}

/**
 * The companion's answer to a [LoadRequest] (`report`). Mirror of its `HostLoadReport`. Every field
 * has a default, so a document of another shape decodes instead of throwing.
 */
internal data class LoadReport(
    val requestId: String = "",
    val status: LoadStatus? = null,
    val durationMs: Long = 0,
    val pluginName: String = "",
    val message: String? = null,
    /** The plugin it builds on that is the reason, as that one did not start. */
    val failedDependency: String? = null,
    val notRunning: List<NotRunning> = emptyList(),
)

/** Another plugin that the server has and does not run. Mirror of its `HostNotRunning`. */
internal data class NotRunning(
    val name: String = "",
    /** The file of one that is not even loaded, which is what the log calls it by. */
    val jar: String? = null,
)

/** Outcome of waiting for a [LoadReport]. */
internal sealed interface LoadWaitResult {
  data class Ok(val report: LoadReport) : LoadWaitResult

  /** [message] is meant for the user. */
  data class Failed(val message: String, val report: LoadReport) : LoadWaitResult

  object TimedOut : LoadWaitResult

  /** The server died or the connection dropped: no answer can arrive any more. */
  object ServerExited : LoadWaitResult
}

/**
 * One short line on what to look at after a failed load, or null when it did not fail. `propel dev
 * exec` says it as well, in another terminal.
 */
internal fun loadFailureHint(result: LoadWaitResult): String? =
    when (result) {
      is LoadWaitResult.Ok -> null
      is LoadWaitResult.Failed ->
          if (GENERATED_YML.containsMatchIn(result.message))
              "plugin.yml is generated from the propel { } block in build.gradle.kts: check that " +
                  "block and rebuild."
          else "The server's log, where 'propel dev' runs, has the whole error"
      LoadWaitResult.TimedOut -> "The plugin never reported back. $LOG_MAY_TELL"
      LoadWaitResult.ServerExited ->
          "The server crashed while loading, likely in the plugin's static initializer or " +
              "onEnable. $LOG_MAY_TELL"
    }

private const val LOG_MAY_TELL = "The server's log, where 'propel dev' runs, may say why"

/** `plugin.yml`, but not `paper-plugin.yml`, whose message already says what to do. */
private val GENERATED_YML = Regex("""(?<!paper-)plugin\.yml""", RegexOption.IGNORE_CASE)
