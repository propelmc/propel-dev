package dev.propelmc.cli.commands

/**
 * How a command ends, by the code of the error alone. **Mirrors the table in
 * `docs/module-contract.md` of `propelmc/propel`**, which every module of Propel follows: a new
 * code gets its place there first.
 */
internal object ExitCodes {
  private const val INTERNAL = 1
  private const val CHECK = 10
  private const val SERVER = 11
  private const val PLUGIN = 12
  private const val RUNTIME = 13
  private const val ARGUMENT = 14

  /** 128 and the signal's number, as shells have it: SIGINT, which Ctrl-C sends. */
  const val CANCELLED = 130

  /** The same for SIGTERM, which is what `kill` sends. */
  const val TERMINATED = 143

  private val CODES =
      mapOf(
          CHECK to setOf("expect_not_matched", "timeout"),
          SERVER to
              setOf(
                  "boot_failed",
                  "restore_failed",
                  "guest_crashed",
                  "step_failed",
                  "snapshot_stale",
                  "unsupported_snapshot",
                  "flush_failed",
                  "download_failed",
                  "remote_fetch_failed",
                  "remote_store_failed",
                  "server_busy",
              ),
          PLUGIN to setOf("build_failed", "plugin_failed", "plugin_load_failed", "command_failed"),
          RUNTIME to
              setOf(
                  "daemon_unreachable",
                  "unauthorized",
                  "version_mismatch",
                  "capacity_exhausted",
                  "env_unsupported",
                  "not_implemented",
                  "infra_kvm_entry_failed",
                  "in_use",
              ),
          ARGUMENT to
              setOf(
                  "invalid_argument",
                  "recipe_invalid",
                  "not_found",
                  "name_conflict",
                  "durable_ineligible",
              ),
          CANCELLED to setOf("cancelled"),
      )

  fun of(code: String): Int = CODES.entries.firstOrNull { code in it.value }?.key ?: INTERNAL
}
