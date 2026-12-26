package dev.propelmc.cli.propel

/**
 * What a Propel runtime offers: the `features` of `GET /v1/health` and of `propel-engine connect
 * --json`. **Mirrors the catalog in `docs/api-v1.md` of `propelmc/engine`.** Propel Dev looks at
 * them before it plans, instead of trying a route and reading its refusal:
 * - without one of [REQUIRED] it does not start at all ([requireAll]);
 * - without [CHECKPOINT] (a gVisor runtime) a server is built as a whole, never in layers;
 * - without [PLUGINS_RESOLVE] the jars of published plugins are known only from the cache;
 * - without [COOL] a snapshot that no server needs any more leaves the memory when Propel sees fit;
 * - without [RESET_SNAPSHOT] a server from another snapshot does not take the old one's place, so
 *   its address may be another and players have to join again;
 * - without [OWNER] no server says that it is Propel Dev's, as the runtime refuses what it does not
 *   know.
 *
 * A runtime from before the field sends none, and so lacks every one.
 */
internal class Features(names: Collection<String>) {
  val names: Set<String> = names.toSortedSet()

  operator fun contains(name: String) = name in names

  /** Those of [REQUIRED] that this runtime lacks, in [REQUIRED]'s order. */
  val missing: List<String>
    get() = REQUIRED.filterNot(::contains)

  val takesCheckpoints: Boolean
    get() = CHECKPOINT in this

  val resolvesPlugins: Boolean
    get() = PLUGINS_RESOLVE in this

  val coolsSnapshots: Boolean
    get() = COOL in this

  val resetsIntoSnapshots: Boolean
    get() = RESET_SNAPSHOT in this

  val knowsOwners: Boolean
    get() = OWNER in this

  /** This, or a [PropelTooOldException] when one of [REQUIRED] is missing. */
  fun requireAll(): Features {
    if (missing.isNotEmpty()) throw PropelTooOldException(missing)
    return this
  }

  override fun toString() = names.joinToString(prefix = "[", postfix = "]")

  companion object {
    const val BLOBS = "blobs"
    const val METADATA = "instances.metadata"
    const val RENEW_ENTROPY = "guest.renew_entropy"
    const val CHECKPOINT = "instances.checkpoint"
    const val PLUGINS_RESOLVE = "plugins.resolve"
    const val COOL = "snapshots.cool"
    const val RESET_SNAPSHOT = "instances.reset_snapshot"
    const val OWNER = "instances.owner"

    /**
     * What every session takes: the blobs carry the plugins, the metadata the session's token, and
     * without renewed random generators the servers of one snapshot would share entity ids.
     *
     * `engine_min` in `scripts/module-manifest.sh` is the first runtime with all of them: one added
     * here raises it there, or `propel update` would keep a runtime that this refuses.
     */
    val REQUIRED = listOf(BLOBS, METADATA, RENEW_ENTROPY)
  }
}
