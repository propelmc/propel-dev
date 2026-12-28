package dev.propelmc.companion.host

import com.google.gson.annotations.SerializedName

/**
 * Mirror of the CLI's `LoadRequest`: same JSON shape, no cross-module dependency. Every path is a
 * path inside the guest, where the CLI put the build before asking for the load.
 */
data class HostLoadRequest(
    val requestId: String = "",
    val jarPath: String = "",
    val pluginName: String = "",
    val classesDirs: List<String> = emptyList(),
    val resourcesDir: String = "",
    val runtimeClasspath: List<String> = emptyList(),
    /** Whose classes the agent has to record, every one's if there are none. */
    val recordedPackages: List<String> = emptyList(),
) {
  /** Nothing is to be loaded: the plugin is one that the server loads itself, as it starts. */
  val isOfServer: Boolean
    get() = jarPath.isEmpty()
}

/** Terminal load outcome. Mirror of the CLI's `LoadStatus`; serialized as the lowercase value. */
enum class HostLoadStatus {
  @SerializedName("ok") OK,
  @SerializedName("failed") FAILED,
}

/**
 * The host's answer to one load request, sent as a `report` message. Mirror of the CLI's
 * `LoadReport`. [requestId] echoes the request so the CLI can discard stale answers.
 */
data class HostLoadReport(
    val requestId: String,
    val status: HostLoadStatus,
    val durationMs: Long,
    val pluginName: String,
    val message: String? = null,
    /** The plugin it builds on that is the reason, as that one did not start. */
    val failedDependency: String? = null,
    val notRunning: List<HostNotRunning> = emptyList(),
    /** The [LoopbackPorts], once the plugin was loaded. */
    val loopbackPorts: List<Int> = emptyList(),
    /** The other plugins that have data which nobody keeps, once the plugin was loaded. */
    val unkept: List<String> = emptyList(),
    /** What [FreeMemory] says, once the plugin was loaded. */
    val freeMemoryMib: Int? = null,
)

/** Another plugin that this server has and does not run. Mirror of the CLI's `NotRunning`. */
data class HostNotRunning(
    val name: String,
    /** The file of one that is not even loaded, which is what the log calls it by. */
    val jar: String? = null,
)

/** What [InnerPluginHost.handleRequest] came to. */
sealed class HostLoadResult {
  abstract val durationMs: Long

  data class Ok(val pluginName: String, override val durationMs: Long) : HostLoadResult()

  data class Failed(
      val message: String,
      override val durationMs: Long,
      val failedDependency: String? = null,
  ) : HostLoadResult()
}
