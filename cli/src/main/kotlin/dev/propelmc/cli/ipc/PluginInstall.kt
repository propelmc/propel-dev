package dev.propelmc.cli.ipc

import dev.propelmc.cli.config.LateStart
import dev.propelmc.cli.config.WaitingJar
import dev.propelmc.cli.gradle.ProjectMetadata

/**
 * Makes the project's server of one that started without any of its plugins (`installPlugins`). A
 * bundle follows as `chunk`s, with the jars of [loadNow] in [NOW], those of [waiting] in [WAITING],
 * and in [FILES] what the recipe copies to the plugins' data. Mirror of the companion's
 * `HostInstallPluginsRequest` and of the directories that its `PluginInstaller` knows.
 */
internal data class InstallPluginsRequest(
    val requestId: String,
    /** The jars of the plugins to load right away, each after those it builds on. */
    val loadNow: List<String> = emptyList(),
    /** The plugins that start with the developer's, in their order. */
    val waiting: List<WaitingPlugin> = emptyList(),
) {
  companion object {
    const val NOW = "now"
    const val WAITING = "waiting"
    const val FILES = "files"
  }
}

/**
 * One plugin whose jar is set aside, as [InstallPluginsRequest] and the list in the snapshot have
 * it. Mirror of the companion's `WaitingPlugin`.
 */
internal data class WaitingPlugin(
    val name: String,
    val jar: String,
    val start: LateStart,
    val provides: List<String> = emptyList(),
) {
  companion object {
    fun of(plugin: WaitingJar): WaitingPlugin {
      val descriptor = plugin.jar.descriptor
      return WaitingPlugin(
          descriptor.name,
          plugin.jar.fileName,
          plugin.start,
          descriptor.provides,
      )
    }
  }
}

/**
 * The project's plugin to a companion that has to find out itself which of the server's others are
 * to wait. A file in the snapshot. Mirror of the companion's `PluginNode`, as far as it goes here.
 */
internal data class DevelopedPlugin(
    val name: String,
    val provides: List<String>,
    val depend: List<String>,
    val softdepend: List<String>,
    val loadbefore: List<String>,
    val keepData: List<String>,
) {
  companion object {
    fun of(metadata: ProjectMetadata): DevelopedPlugin =
        metadata.descriptor.let {
          DevelopedPlugin(
              it.name,
              it.provides,
              it.depend,
              it.softdepend,
              it.loadbefore,
              it.keepData,
          )
        }
  }
}

/**
 * The companion's answer, once every plugin of `loadNow` runs (`pluginsInstalled`). Mirror of its
 * `HostPluginsInstalled`.
 */
internal data class PluginsInstalled(
    override val requestId: String = "",
    override val status: TransferStatus? = null,
    /** The plugins that run now. */
    val loaded: List<String> = emptyList(),
    /** Whose data is to be kept from here on, as in the `welcome`. */
    val dependencies: List<String> = emptyList(),
    val durationMs: Long = 0,
    override val message: String? = null,
) : BundleReport
