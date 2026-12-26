package dev.propelmc.cli.config

/**
 * A project's `propel.toml`: the recipe Propel builds a server from (its `docs/recipe.md`).
 *
 * A field the file leaves out is null or empty here, never its default: Propel owns the defaults,
 * and what is written back or sent on says only what the project said.
 */
data class PropelToml(
    val server: ServerSpec,
    val schema: Long? = null,
    val name: String? = null,
    val plugins: List<PluginSource> = emptyList(),
    /** Fabric's counterpart of [plugins]. */
    val mods: List<PluginSource> = emptyList(),
    val files: List<FileCopy> = emptyList(),
    /** `[world] path`: a directory to start the world from. */
    val world: String? = null,
    val vm: VmSpec = VmSpec(),
    val java: JavaSpec = JavaSpec(),
    val network: NetworkSpec = NetworkSpec(),
    val snapshot: SnapshotSpec = SnapshotSpec(),
    val dev: DevSpec = DevSpec(),
) {
  /** The world directory's name (`level-name`), with Propel's default applied. */
  val levelName: String
    get() = server.properties[LEVEL_NAME]?.toString() ?: "world"

  companion object {
    const val FILE_NAME = "propel.toml"
    const val LEVEL_NAME = "level-name"
  }
}

/** `[server]`. */
data class ServerSpec(
    /** `paper`, `folia`, `purpur`, `fabric`, `velocity` or `vanilla`. */
    val software: String,
    val source: ServerSource,
    val sha256: String? = null,
    /** Fabric's installer version. */
    val installer: String? = null,
    /** Null when the file does not say, which only a proxy may. */
    val eula: Boolean? = null,
    /** `server.properties`: each value a [Boolean], a [Long] or a [String]. */
    val properties: Map<String, Any> = emptyMap(),
    /** `velocity.toml`: TOML values, nested tables as maps. */
    val velocity: Map<String, Any> = emptyMap(),
    /** `[server.velocity] forwarding_secret_file`: a project file, not a `velocity.toml` key. */
    val forwardingSecretFile: String? = null,
    val seedFiles: List<SeedFile> = emptyList(),
) {
  /** The `type` string: `paper@26.3`, `paper@26.3#273`, `fabric@26.3+0.20.1`, or `paper`. */
  val type: String
    get() =
        when (source) {
          is ServerSource.Managed ->
              software +
                  "@${source.version}" +
                  source.build?.let { "#$it" }.orEmpty() +
                  source.loader?.let { "+$it" }.orEmpty()
          is ServerSource.Jar,
          is ServerSource.Url -> software
        }

  /** Paper and its forks, which load Bukkit plugins. */
  val isPaperFamily: Boolean
    get() = software in PAPER_FAMILY

  val isProxy: Boolean
    get() = software == VELOCITY

  companion object {
    const val PAPER = "paper"
    const val FOLIA = "folia"
    const val PURPUR = "purpur"
    const val FABRIC = "fabric"
    const val VELOCITY = "velocity"
    const val VANILLA = "vanilla"

    val MANAGED = listOf(PAPER, FOLIA, PURPUR, FABRIC, VELOCITY)

    /** What a project may bring its own jar for. */
    val CUSTOM = listOf(PAPER, VANILLA, VELOCITY)
    private val PAPER_FAMILY = setOf(PAPER, FOLIA, PURPUR)
  }
}

/** Where the server jar comes from. */
sealed interface ServerSource {
  /** Resolved by Propel; the newest stable build unless [build] or Fabric's [loader] pins one. */
  data class Managed(val version: String, val build: Long? = null, val loader: String? = null) :
      ServerSource

  /** A jar in the project. */
  data class Jar(val path: String) : ServerSource

  data class Url(val url: String) : ServerSource
}

/** A file a custom server's first start would otherwise download. */
data class SeedFile(val dest: String, val url: String, val sha256: String)

/** An entry of `plugins` or `mods`. */
sealed interface PluginSource {
  /** A plugin that is published somewhere, and that Propel downloads. */
  sealed interface Remote : PluginSource

  data class Modrinth(val project: String, val version: String) : Remote

  data class Url(val url: String, val sha256: String) : Remote

  /** A jar, or a directory of jars, relative to the project. */
  data class Path(val path: String) : PluginSource
}

/**
 * Copies a project file into the server directory; with [ifMissing], only where the server has none
 * yet. That matters in a dev session, which brings data from server to server. Propel itself starts
 * every server from an empty directory.
 */
data class FileCopy(val src: String, val dest: String, val ifMissing: Boolean? = null)

data class VmSpec(
    val memoryMib: Long? = null,
    val vcpus: Long? = null,
    val runMib: Long? = null,
    val tmpMib: Long? = null,
)

data class JavaSpec(
    /** `1G` or `1536M`. */
    val heap: String? = null,
    val args: List<String> = emptyList(),
)

data class NetworkSpec(
    /** Guest ports to expose besides the game port. */
    val ports: List<Long> = emptyList(),
    val egress: String? = null,
    val dns: List<String> = emptyList(),
)

data class SnapshotSpec(
    /** `slp` or `log:<regex>`. */
    val ready: String? = null,
    val warmup: List<Warmup> = emptyList(),
    val settle: HumanDuration? = null,
    val prep: Boolean? = null,
    val maxAge: HumanDuration? = null,
    val debugExec: Boolean? = null,
    val warmupJoin: Boolean? = null,
    /**
     * Whether the server starts once before the start that the snapshot is of: always, or, when
     * false, only if it must. Null leaves it to Propel, which does so for most plugins' sake.
     */
    val bake: Boolean? = null,
    /** False when all plugins are to start with the server, also where only one has changed. */
    val layers: Boolean? = null,
)

/**
 * `[dev]`: what `propel dev` would otherwise be told each time, by the options of the same name. It
 * is this program's alone. Propel refuses the table, so it is never sent there.
 */
data class DevSpec(
    val port: Long? = null,
    val mode: RequestedMode? = null,
    /** Other plugins whose data every fresh server is to get, too, by name. No option has them. */
    val keepData: List<String> = emptyList(),
)

/** A console line to run before the snapshot, and the output to wait for. */
data class Warmup(
    val line: String,
    val expect: String? = null,
    val timeout: HumanDuration? = null,
)

/** A `propel.toml` that Propel would refuse. Holds every problem, so one run shows them all. */
class PropelTomlException(val origin: String, val problems: List<String>) :
    Exception("$origin: ${problems.joinToString("; ")}") {
  /** The line to print above the [problems]. */
  val headline = "$origin has ${if (problems.size == 1) "a problem" else "problems"}"
}
