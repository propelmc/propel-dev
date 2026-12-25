package dev.propelmc.cli.config

/**
 * What a dynamic session's snapshot is made with where the recipe does not say, and Propel's own
 * default is for a server that is built once and started often. This one is built often.
 */
data class SnapshotTuning(
    /** Half of it is the heap. There is less to write and to restore than of Propel's 2 GiB. */
    val memoryMib: Long = LEAN_MEMORY_MIB,
    /** Whether a world is loaded before the snapshot, so that the first one after it is faster. */
    val warmupWorld: Boolean = false,
) {
  companion object {
    const val MEMORY = "PROPEL_DEV_MEMORY_MIB"
    const val WARMUP_WORLD = "PROPEL_DEV_WARMUP_WORLD"
    const val LEAN_MEMORY_MIB = 1536L

    fun of(environment: Map<String, String>) =
        SnapshotTuning(
            // What is no number is refused, like any other size that Propel does not have.
            memoryMib =
                environment[MEMORY]?.takeIf { it.isNotBlank() }?.let { it.toLongOrNull() ?: 0 }
                    ?: LEAN_MEMORY_MIB,
            warmupWorld = environment[WARMUP_WORLD] == "1",
        )

    fun ofThisUser() = of(System.getenv())

    /** Whether [recipe] leaves the size of a server in dynamic mode to this. */
    fun decidesMemoryOf(recipe: PropelToml) =
        // A heap was chosen for a server of the size that Propel gives it, and may not fit this
        // one.
        recipe.vm.memoryMib == null && recipe.java.heap == null
  }
}
