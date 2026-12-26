package dev.propelmc.cli.config

import dev.propelmc.cli.propel.Blob

/**
 * What Propel refuses in a well-formed recipe, checked the same way here, and what is wrong under
 * `[dev]`. Each problem reads `<field>: <what is wrong>`.
 */
internal object PropelTomlRules {
  const val MAX_EXTRA_PORTS = 19

  /** The port Minecraft listens on in the guest, whatever the recipe says. */
  const val GAME_PORT = 25565L
  private val PORTS = 1L..UShort.MAX_VALUE.toLong()

  /** The largest integer JSON numbers hold exactly, as the recipe's hash is taken over JSON. */
  private const val MAX_SAFE_INTEGER = 9_007_199_254_740_991L
  private const val DEFAULT_MEMORY_MIB = 2048L
  private const val MIN_MAX_AGE_MS = 60_000L
  private const val SERVER_JAR = "paper.jar"
  private const val CONFINED = "must be a relative path inside the project (no absolute path or ..)"
  private const val JAR_OUTSIDE =
      "is outside the project. Have the build that makes the jar put it into this project"
  private const val EULA_URL = "https://aka.ms/MinecraftEULA"

  private const val MIN_MEMORY_MIB = 512L
  private const val MAX_MEMORY_MIB = 262_144L
  private const val MAX_VCPUS = 64L
  private val MEMORY_MIB = MIN_MEMORY_MIB..MAX_MEMORY_MIB
  private val VCPUS = 1L..MAX_VCPUS
  private const val MIB_PER_GIB = 1024

  private const val IPV4_OCTETS = 4
  private const val IPV4_BITS = 32
  private const val OCTET_VALUES = 256

  /** What Propel's `nat` egress drops: private, link-local and reserved ranges. */
  private val UNREACHABLE =
      listOf(
              "0.0.0.0/8",
              "10.0.0.0/8",
              "100.64.0.0/10",
              "127.0.0.0/8",
              "168.63.129.16/32",
              "169.254.0.0/16",
              "172.16.0.0/12",
              "192.0.0.0/24",
              "192.168.0.0/16",
              "224.0.0.0/3",
          )
          .map(::range)
  private const val MIN_RUN_MIB = 64L
  private const val MIN_TMP_MIB = 16L

  private val NAME = Regex("[a-z0-9][a-z0-9._-]{0,62}")
  private val VERSION = Regex("[A-Za-z0-9._-]+")
  private val HEAP = Regex("([0-9]+)([GgMm])")

  /** Server files Propel writes itself; nothing may be copied to or under them. */
  private val WRITTEN_BY_PROPEL =
      listOf("eula.txt", "server.properties", ".propel", "velocity.toml", "forwarding.secret")

  /** Directories and files a world would land on. */
  private val RESERVED_LEVEL_NAMES =
      setOf(
          "plugins",
          SERVER_JAR,
          "eula.txt",
          "server.properties",
          "bukkit.yml",
          ".propel",
          "logs",
          "libraries",
          "versions",
          "cache",
          "config",
          "mods",
          ".fabric",
      )

  fun problems(recipe: PropelToml): List<String> = buildList {
    recipe.schema?.let { if (it != 1L) add("schema: must be 1, got $it") }
    recipe.name?.let { name ->
      if (!NAME.matches(name)) add("name: \"$name\" must match $NAME")
      if (name.startsWith("snp_")) add("name: \"$name\" must not start with snp_, as ids do")
    }
    server(recipe.server)
    if (recipe.server.isProxy) proxy(recipe) else minecraftServer(recipe.server)
    plugins(recipe)
    files(recipe.files)
    recipe.world?.let { if (!RecipePaths.isConfined(it)) add("world.path: \"$it\" $CONFINED") }
    vm(recipe.vm)
    java(recipe.java, recipe.vm.memoryMib ?: DEFAULT_MEMORY_MIB)
    network(recipe.network)
    snapshot(recipe)
    recipe.dev.port?.let { if (it !in PORTS) add("dev.port: $it is not a port") }
  }

  // ── [server] ────────────────────────────────────────────────────────

  private fun MutableList<String>.server(server: ServerSpec) {
    server.sha256?.let { digest("server.sha256", it) }
    when (val source = server.source) {
      is ServerSource.Managed -> managed(server, source)
      is ServerSource.Jar ->
          if (!RecipePaths.isConfined(source.path)) add("server.jar: \"${source.path}\" $CONFINED")
      is ServerSource.Url -> {
        http("server.url", source.url)
        if (server.sha256 == null) {
          add("server.sha256: required with url, as Propel runs only a jar it can verify")
        }
      }
    }
    if (server.source !is ServerSource.Managed && server.software !in ServerSpec.CUSTOM) {
      add("server.type: a custom jar runs as one of ${ServerSpec.CUSTOM.joinToString()}")
    }
    server.installer?.let { installer(server, it) }
    if (!server.isProxy && (server.velocity.isNotEmpty() || server.forwardingSecretFile != null)) {
      add("server.velocity: only a velocity proxy takes [server.velocity]")
    }
    destinations("server.seed_files", server.seedFiles.map { it.dest })
    server.seedFiles.forEachIndexed { i, seed ->
      http("server.seed_files[$i].url", seed.url)
      digest("server.seed_files[$i].sha256", seed.sha256)
    }
  }

  private fun MutableList<String>.installer(server: ServerSpec, installer: String) {
    if (server.software != ServerSpec.FABRIC || server.source !is ServerSource.Managed) {
      add("server.installer: only a managed fabric server takes an installer version")
    } else if (!VERSION.matches(installer)) {
      add("server.installer: \"$installer\" is not a Fabric installer version")
    }
  }

  private fun MutableList<String>.managed(server: ServerSpec, source: ServerSource.Managed) {
    val fabric = server.software == ServerSpec.FABRIC
    if (!VERSION.matches(source.version)) {
      add("server.type: \"${source.version}\" is not a version")
    }
    if (source.build != null && fabric) {
      add("server.type: Fabric has no build numbers; pin its loader: fabric@<version>+<loader>")
    }
    source.loader?.let {
      if (!fabric) add("server.type: \"+$it\" names a Fabric loader; pin a build with #<build>")
      else if (!VERSION.matches(it)) add("server.type: \"$it\" is not a Fabric loader version")
    }
    if (server.seedFiles.isNotEmpty()) {
      add("server.seed_files: only a custom jar (jar or url) takes seed files")
    }
  }

  private fun MutableList<String>.proxy(recipe: PropelToml) {
    val server = recipe.server
    if (server.eula != null) add("server.eula: Velocity has no EULA to accept; remove it")
    if (server.properties.isNotEmpty()) {
      add("server.properties: Velocity has none; configure it under [server.velocity]")
    }
    if (recipe.world != null) add("world: Velocity is a proxy and has no world; remove [world]")
    server.forwardingSecretFile?.let {
      if (!RecipePaths.isConfined(it)) {
        add("server.velocity.forwarding_secret_file: \"$it\" $CONFINED")
      }
    }
    for (key in listOf("bind", "forwarding-secret-file", "forwarding-secret", "config-version")) {
      if (key in server.velocity) add("server.velocity.$key: set by Propel; remove it")
    }
    if ("try" in server.velocity) {
      add("server.velocity.try: belongs under [server.velocity.servers]")
    }
    server.velocity.forEach { (key, value) -> velocityValue("server.velocity.$key", value) }
  }

  private fun MutableList<String>.velocityValue(path: String, value: Any) {
    when (value) {
      is Map<*, *> -> value.forEach { (key, child) -> velocityValue("$path.$key", child!!) }
      is List<*> -> value.forEachIndexed { i, child -> velocityValue("$path[$i]", child!!) }
      is Long -> integer(path, value)
      is Double -> if (!value.isFinite()) add("$path: $value is not a finite number")
      is String,
      is Boolean -> Unit
      else -> add("$path: a date or time is not a velocity.toml value")
    }
  }

  private fun MutableList<String>.minecraftServer(server: ServerSpec) {
    if (server.eula == null) {
      add(
          "server.eula: missing. Propel never implies the Minecraft EULA: " +
              "accept it ($EULA_URL) with eula = true"
      )
    }
    server.properties.forEach { (key, value) ->
      if (value is Long) integer("server.properties.$key", value)
    }
    if ("server-port" in server.properties) {
      add("server.properties.server-port: the game port is always $GAME_PORT in the guest")
    }
    val level = server.properties[PropelToml.LEVEL_NAME]?.toString() ?: return
    if (RecipePaths.normalize(level) != level || '/' in level) {
      add("server.properties.level-name: \"$level\" must be one directory name")
    } else if (level in RESERVED_LEVEL_NAMES) {
      add("server.properties.level-name: \"$level\" is the server's own; pick another world name")
    }
  }

  // ── plugins, files ──────────────────────────────────────────────────

  private fun MutableList<String>.plugins(recipe: PropelToml) {
    val server = recipe.server
    if (recipe.plugins.isNotEmpty() && !server.isPaperFamily && !server.isProxy) {
      val instead = if (server.software == ServerSpec.FABRIC) "; use mods = […]" else ""
      add("plugins: ${server.software} loads no plugins$instead")
    }
    if (recipe.mods.isNotEmpty() && server.software != ServerSpec.FABRIC) {
      add("mods: only fabric loads mods, not ${server.software}")
    }
    recipe.plugins.forEachIndexed { i, source -> plugin("plugins[$i]", source) }
    recipe.mods.forEachIndexed { i, source -> plugin("mods[$i]", source) }
  }

  private fun MutableList<String>.plugin(field: String, source: PluginSource) {
    when (source) {
      is PluginSource.Modrinth ->
          if (source.project.isBlank() || source.version.isBlank()) {
            add("$field: modrinth needs a project and an exact version")
          }
      is PluginSource.Url -> {
        http("$field.url", source.url)
        digest("$field.sha256", source.sha256)
      }
      is PluginSource.Path ->
          if (source.path.isBlank()) add("$field.path: must not be empty")
          else if (RecipePaths.isAbsolute(source.path)) {
            add("$field.path: \"${source.path}\" must be a path relative to the project")
          } else if (!RecipePaths.isConfined(source.path)) {
            add("$field.path: \"${source.path}\" $JAR_OUTSIDE")
          }
    }
  }

  private fun MutableList<String>.files(files: List<FileCopy>) {
    files.forEachIndexed { i, file ->
      if (!RecipePaths.isConfined(file.src)) add("files[$i].src: \"${file.src}\" $CONFINED")
    }
    destinations("files", files.map { it.dest })
  }

  private fun MutableList<String>.destinations(field: String, destinations: List<String>) {
    val seen = mutableSetOf<String>()
    destinations.forEachIndexed { i, written ->
      val dest = RecipePaths.normalize(written)
      when {
        dest == null ->
            add("$field[$i].dest: \"$written\" must be a relative path inside the server directory")
        dest == SERVER_JAR || WRITTEN_BY_PROPEL.any { dest == it || dest.startsWith("$it/") } ->
            add("$field[$i].dest: \"$dest\" is written by Propel")
        !seen.add(dest) -> add("$field[$i].dest: duplicate \"$dest\"")
      }
    }
  }

  // ── [vm], [java], [network], [snapshot] ─────────────────────────────

  /** What is wrong with [mib] as a server's memory, or null. [field] is where it was said. */
  fun memoryProblem(field: String, mib: Long): String? =
      if (mib in MEMORY_MIB && mib % 2 == 0L) null else "$field: must be even and in $MEMORY_MIB"

  private fun MutableList<String>.vm(vm: VmSpec) {
    vm.memoryMib?.let { memoryProblem("vm.memory_mib", it) }?.let(::add)
    vm.vcpus?.let { if (it !in VCPUS) add("vm.vcpus: must be in $VCPUS") }
    vm.runMib?.let {
      if (it !in MIN_RUN_MIB..UInt.MAX_VALUE.toLong()) {
        add("vm.run_mib: must be in $MIN_RUN_MIB..${UInt.MAX_VALUE}")
      }
    }
    vm.tmpMib?.let {
      if (it !in MIN_TMP_MIB..UInt.MAX_VALUE.toLong()) {
        add("vm.tmp_mib: must be in $MIN_TMP_MIB..${UInt.MAX_VALUE}")
      }
    }
  }

  private fun MutableList<String>.java(java: JavaSpec, memoryMib: Long) {
    java.heap?.let { heap ->
      val mib = heapMib(heap)
      if (mib == null) add("java.heap: \"$heap\" is not a size (1G, 1536M)")
      else if (mib >= memoryMib) {
        add("java.heap: $heap must be smaller than vm.memory_mib ($memoryMib MiB)")
      }
    }
    java.args.forEachIndexed { i, arg ->
      JavaArgs.problem(arg)?.let { add("java.args[$i] \"$arg\": $it") }
    }
  }

  private fun heapMib(heap: String): Long? {
    val (count, unit) = HEAP.matchEntire(heap)?.destructured ?: return null
    val mib = count.toUIntOrNull()?.toLong()?.times(if (unit.equals("g", true)) MIB_PER_GIB else 1)
    return mib?.takeIf { it in 1..UInt.MAX_VALUE.toLong() }
  }

  private fun MutableList<String>.network(network: NetworkSpec) {
    if (network.egress != null && network.egress !in setOf("none", "nat")) {
      add("network.egress: \"${network.egress}\" is not one of none, nat")
    }
    if (network.ports.size > MAX_EXTRA_PORTS) {
      add("network.ports: at most $MAX_EXTRA_PORTS extra ports")
    }
    network.ports.forEachIndexed { i, port ->
      when {
        port == GAME_PORT -> add("network.ports: $port is the game port, which is always exposed")
        port !in PORTS -> add("network.ports: $port is not a port")
        network.ports.indexOf(port) != i -> add("network.ports: duplicate $port")
      }
    }
    for (address in network.dns) {
      val ip = ipv4(address)
      if (ip == null) add("network.dns: \"$address\" is not an IPv4 address")
      else if (UNREACHABLE.any { ip in it }) {
        add("network.dns: \"$address\" is not a public address, which is all nat egress reaches")
      }
    }
  }

  private fun ipv4(address: String): Long? {
    val octets =
        address.split('.').mapNotNull { part ->
          part.takeIf { it == "0" || !it.startsWith("0") }?.toUByteOrNull()?.toLong()
        }
    val isAddress = octets.size == IPV4_OCTETS && address.count { it == '.' } == IPV4_OCTETS - 1
    return if (isAddress) octets.fold(0L) { ip, octet -> ip * OCTET_VALUES + octet } else null
  }

  /** The addresses of a `<address>/<prefix length>` range. */
  private fun range(cidr: String): LongRange {
    val first = checkNotNull(ipv4(cidr.substringBefore('/')))
    val size = 1L shl (IPV4_BITS - cidr.substringAfter('/').toInt())
    return first until first + size
  }

  private fun MutableList<String>.snapshot(recipe: PropelToml) {
    val snapshot = recipe.snapshot
    snapshot.ready?.let {
      if (it != "slp" && !(it.startsWith("log:") && it.length > "log:".length)) {
        add("snapshot.ready: \"$it\" is not \"slp\" or \"log:<regex>\"")
      }
    }
    snapshot.warmup.forEachIndexed { i, warmup ->
      if (warmup.line.isBlank() || '\n' in warmup.line) {
        add("snapshot.warmup[$i].line: must be one console line")
      }
      warmup.timeout?.let {
        if (it.millis == 0L) add("snapshot.warmup[$i].timeout: must be more than 0")
        duration("snapshot.warmup[$i].timeout", it)
      }
    }
    snapshot.settle?.let { duration("snapshot.settle", it) }
    snapshot.maxAge?.let {
      if (it.millis < MIN_MAX_AGE_MS) add("snapshot.max_age: must be at least 1m")
      duration("snapshot.max_age", it)
    }
    if (snapshot.warmupJoin == true) warmupJoin(recipe.server)
  }

  private fun MutableList<String>.warmupJoin(server: ServerSpec) {
    if (server.isProxy) {
      add("snapshot.warmup_join: Velocity is a proxy with no world to join; remove it")
    } else if (isOn(server.properties["online-mode"])) {
      add("snapshot.warmup_join: an online-mode server refuses the offline warmup join")
    }
  }

  /** A `server.properties` flag as the server reads it. */
  private fun isOn(value: Any?): Boolean =
      value == true || value is String && value.trimStart(' ', '\t', '\u000c').equals("true", true)

  // ── Shared checks ───────────────────────────────────────────────────

  private fun MutableList<String>.duration(field: String, duration: HumanDuration) {
    if (duration.millis > MAX_SAFE_INTEGER) add("$field: $duration is too long")
  }

  private fun MutableList<String>.integer(field: String, value: Long) {
    if (value !in -MAX_SAFE_INTEGER..MAX_SAFE_INTEGER) add("$field: $value is out of range")
  }

  private fun MutableList<String>.http(field: String, url: String) {
    if (!url.startsWith("https://") && !url.startsWith("http://")) add("$field: must be http(s)")
  }

  private fun MutableList<String>.digest(field: String, digest: String) {
    if (!Blob.isDigest(digest)) add("$field: must be 64 lowercase hex digits")
  }
}

/** The JVM flags Propel owns, or has measured to break a restore. */
internal object JavaArgs {
  private val REFUSED_EXACT =
      mapOf(
          "-XX:+UseZGC" to "only G1 is supported",
          "-XX:+AlwaysPreTouch" to "reads the whole heap back in on every restore",
      )
  private val REFUSED_PREFIXES =
      listOf(
          "-XX:+UseSerialGC" to "only G1 is supported",
          "-XX:+UseParallelGC" to "only G1 is supported",
          "-XX:+UseShenandoahGC" to "only G1 is supported",
          "-XX:G1PeriodicGCInterval" to "reads the whole heap back in on every restore",
          "-Xms" to SET_HEAP,
          "-Xmx" to SET_HEAP,
          "-XX:MaxHeapSize=" to SET_HEAP,
          "-XX:InitialHeapSize=" to SET_HEAP,
          "-XX:MinHeapSize=" to SET_HEAP,
          "-Djava.security.properties=" to "set by Propel",
      )
  private val PROPELS_AGENTS =
      listOf("propel-guard-agent", "propel-renew-agent", "propel-load-agent")
  private const val SET_HEAP = "set the heap with java.heap"

  fun problem(arg: String): String? {
    val flag = arg.trim()
    return when {
      !arg.startsWith('-') -> "not a JVM option: it must start with -"
      flag.startsWith("-javaagent:") && PROPELS_AGENTS.any(flag::contains) -> "installed by Propel"
      flag in REFUSED_EXACT -> REFUSED_EXACT[flag]
      else -> REFUSED_PREFIXES.firstOrNull { (prefix, _) -> flag.startsWith(prefix) }?.second
    }
  }
}
