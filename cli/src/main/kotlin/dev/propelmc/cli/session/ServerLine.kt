package dev.propelmc.cli.session

import dev.propelmc.cli.config.SnapshotTuning
import dev.propelmc.cli.propel.Snapshot
import dev.propelmc.cli.util.Platform
import dev.propelmc.cli.util.formatAge
import java.time.DateTimeException
import java.time.Instant

/**
 * What the server from [snapshot] for [plan] is, for the user: `paper@1.21.11#69 · 1.5 GiB, 4
 * CPUs`. A plugin can feel all of that. Where the size is from [tuning], and so not Propel's own
 * default, it also says where to change it.
 */
internal fun serverLine(plan: Plan, snapshot: Snapshot, tuning: SnapshotTuning): String {
  val (memoryMib, vcpus) = snapshot.fingerprint
  val name = nameOf(snapshot.guest.server) ?: plan.recipe.server.type
  val size = Platform.formatSize(memoryMib shl MIB_BITS)
  val from =
      when {
        plan.isNative || !SnapshotTuning.decidesMemoryOf(plan.recipe) -> ""
        tuning.memoryMib == SnapshotTuning.LEAN_MEMORY_MIB ->
            " (dev's default; [vm] memory_mib in propel.toml changes it)"
        else -> " (${SnapshotTuning.MEMORY})"
      }
  return "$name · $size$from, $vcpus CPU${if (vcpus == 1L) "" else "s"}"
}

/** Null for a jar of the project's own, which has no build that anybody else knows. */
private fun nameOf(server: Snapshot.Server): String? {
  val build = server.build?.let { "#$it" } ?: server.loader?.let { "+$it" } ?: return null
  return "${server.type}@${server.version}$build"
}

/** `snapshot from 3h12m ago`, or null for one that was built just now. */
internal fun ageLine(snapshot: Snapshot, now: Instant = Instant.now()): String? {
  if (!snapshot.cached) return null
  val created =
      try {
        Instant.parse(snapshot.createdAt)
      } catch (_: DateTimeException) {
        return null
      }
  return "snapshot from ${formatAge(now.toEpochMilli() - created.toEpochMilli())} ago"
}

private const val MIB_BITS = 20
