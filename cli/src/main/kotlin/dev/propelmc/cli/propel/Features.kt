package dev.propelmc.cli.propel

/**
 * What a Propel runtime offers: the `features` of `GET /v1/health` and of `propel-engine connect
 * --json`. **Mirrors the catalog in Propel's `docs/api-v1.md`.** Propel Dev looks at them before it
 * plans, instead of trying a route and reading its refusal:
 * - without one of [REQUIRED] it does not start at all ([requireAll]);
 * - without [CHECKPOINT] (a gVisor runtime) a server is built as a whole, never in layers;
 * - without [PLUGINS_RESOLVE] the jars of published plugins are known only from the cache.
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

    /**
     * What every session takes: the blobs carry the plugins, the metadata the session's token, and
     * without renewed random generators the servers of one snapshot would share entity ids.
     */
    val REQUIRED = listOf(BLOBS, METADATA, RENEW_ENTROPY)
  }
}
