package dev.propelmc.cli.config

import dev.propelmc.cli.gradle.ProjectMetadata

/** What `--mode` asks for, or `mode` under `[dev]`. */
enum class RequestedMode {
  AUTO,
  NATIVE;

  /** As it is written. */
  override fun toString() = name.lowercase()

  companion object {
    fun parse(text: String): RequestedMode? = entries.find { "$it" == text }
  }
}

/** How a structural change reaches the server. */
enum class ReloadMode {
  /** The companion loads the plugin into a fresh server restored from the base snapshot. */
  DYNAMIC,

  /** The plugin is part of the snapshot, and Paper loads it at boot as in production. */
  NATIVE,
}

/**
 * The mode a session runs in. [reason] says why it is [ReloadMode.NATIVE] when nobody asked for
 * that. [instant] is whether the companion, and so the patching of method bodies, works on this
 * server at all.
 */
data class ModeSelection(val mode: ReloadMode, val reason: String?, val instant: Boolean) {

  companion object {
    /** The Bukkit servers the companion runs on. Folia refuses a plugin not made for it. */
    private val COMPANION_SERVERS = setOf(ServerSpec.PAPER, ServerSpec.PURPUR)

    /**
     * Picks the mode for the project [metadata] describes on [server]. A plugin that has to be
     * there when the server boots cannot be loaded into a running one, so it falls back to native.
     *
     * Throws [UnsupportedRecipeException] for a server that cannot run a plugin project.
     */
    fun of(
        requested: RequestedMode,
        server: ServerSpec,
        metadata: ProjectMetadata,
    ): ModeSelection {
      if (server.software in setOf(ServerSpec.VELOCITY, ServerSpec.VANILLA)) {
        throw UnsupportedRecipeException(
            "propel dev runs plugins and mods, and ${server.software} loads neither kind of project"
        )
      }
      if (!runsCompanion(server)) {
        return ModeSelection(
            ReloadMode.NATIVE,
            "${server.software} cannot load a plugin late",
            instant = false,
        )
      }
      val reason = if (requested == RequestedMode.AUTO) bootTimeReason(metadata) else null
      val native = requested == RequestedMode.NATIVE || reason != null
      return ModeSelection(
          if (native) ReloadMode.NATIVE else ReloadMode.DYNAMIC,
          reason,
          instant = true,
      )
    }

    fun runsCompanion(server: ServerSpec): Boolean = server.software in COMPANION_SERVERS

    private fun bootTimeReason(metadata: ProjectMetadata): String? =
        when {
          metadata.paperPlugin -> "paper-plugin.yml requires boot-time load"
          metadata.startsEarly -> "load: STARTUP requires boot-time load"
          else -> null
        }
  }
}

/** A recipe that is fine for Propel but that a dev session cannot run. */
class UnsupportedRecipeException(message: String) : Exception(message)
