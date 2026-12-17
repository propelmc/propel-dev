package dev.propelmc.cli.config

/**
 * What a dynamic session's base snapshot is made with where the recipe does not say. Propel's own
 * defaults are for a server that is built once and started often; this one is built often.
 */
data class SnapshotTuning(
    val vcpus: Long,
    /** Half of it is the heap. There is less to write and to restore than of Propel's 2 GiB. */
    val memoryMib: Long = LEAN_MEMORY_MIB,
    /** Whether a world is loaded before the snapshot, so that the first one after it is faster. */
    val warmupWorld: Boolean = false,
) {
  companion object {
    const val MEMORY = "PROPEL_DEV_MEMORY_MIB"
    const val WARMUP_WORLD = "PROPEL_DEV_WARMUP_WORLD"
    const val LEAN_MEMORY_MIB = 1536L

    /** Paper starts on several threads, but gains nothing from more than a few. */
    private const val MIN_VCPUS = 2
    private const val MAX_VCPUS = 6

    fun of(environment: Map<String, String>, processors: Int) =
        SnapshotTuning(
            vcpus = processors.coerceIn(MIN_VCPUS, MAX_VCPUS).toLong(),
            // What is no number is refused, like any other size that Propel does not have.
            memoryMib =
                environment[MEMORY]?.takeIf { it.isNotBlank() }?.let { it.toLongOrNull() ?: 0 }
                    ?: LEAN_MEMORY_MIB,
            warmupWorld = environment[WARMUP_WORLD] == "1",
        )

    fun ofThisMachine() = of(System.getenv(), Runtime.getRuntime().availableProcessors())
  }
}
