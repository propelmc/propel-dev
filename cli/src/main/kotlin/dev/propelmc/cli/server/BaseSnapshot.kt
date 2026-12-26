package dev.propelmc.cli.server

import dev.propelmc.cli.config.DevWorld
import dev.propelmc.cli.config.Layering
import dev.propelmc.cli.config.WaitingJar
import dev.propelmc.cli.propel.Snapshot

/** The snapshot every server of a session is restored from, and the world it plays in. */
internal data class BaseSnapshot(
    val snapshot: Snapshot,
    val devWorld: DevWorld?,
    /** Whether Propel was not asked to build it just now, so that it may be gone any moment. */
    val isRemembered: Boolean = false,
    /**
     * Whether it was made in layers. Then it knows nothing of the project's own plugin nor of those
     * in [toInstall], not even the files that the recipe has for them, unless they have
     * [downloaded].
     */
    val isLayered: Boolean = false,
    /** The plugins that each server from it gets before the project's own, in this order. */
    val toInstall: List<WaitingJar> = emptyList(),
    /**
     * The names of those that have started once in layer 0. It has the recipe's files for them, and
     * whatever they made and downloaded beside those.
     */
    val downloaded: Set<String> = emptySet(),
    /** Why it was not made in layers, whenever that is news. As of a [Layering.Refused]. */
    val notLayered: String? = null,
    /** What Propel said of that, where [notLayered] has it in other words. */
    val notLayeredInFull: String? = null,
    /**
     * Layer 0, when this one was built as a whole, the next could be made in layers, and layer 0 is
     * not there for that.
     */
    val toWarm: SnapshotOrder? = null,
) {
  /** Whether a server from [other] becomes one from this with a reset. */
  fun isSameAs(other: BaseSnapshot) =
      snapshot.id == other.snapshot.id && devWorld?.name == other.devWorld?.name
}

/**
 * What a preparation comes to by what an earlier one left behind. Nobody has asked Propel whether
 * it is still there.
 */
internal data class RememberedSnapshot(
    /** Another one for whatever can change about the snapshot on this side. */
    val digest: String,
    /** Its id, or the name that only it and those like it have. */
    val idOrName: String,
    val devWorld: DevWorld?,
    /** As [BaseSnapshot.toInstall], or null when it was not made in layers. */
    val waiting: List<WaitingJar>? = null,
    /** As [BaseSnapshot.downloaded]. */
    val downloaded: Set<String> = emptySet(),
    /** As [BaseSnapshot.toWarm], but nobody has looked whether it is there. */
    val toWarm: SnapshotOrder? = null,
) {
  fun asBase(snapshot: Snapshot) =
      BaseSnapshot(
          snapshot.copy(cached = true),
          devWorld,
          isRemembered = true,
          isLayered = waiting != null,
          toInstall = waiting.orEmpty(),
          downloaded = downloaded,
          toWarm = toWarm,
      )
}
