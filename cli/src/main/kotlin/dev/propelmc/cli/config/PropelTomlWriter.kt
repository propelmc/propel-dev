package dev.propelmc.cli.config

/**
 * Writes a recipe as a `propel.toml` a person would: what the project says and nothing else, in the
 * order of Propel's documentation, with the shorthand forms. Reading it back gives an equal recipe.
 */
object PropelTomlWriter {
  /** A key called `type` with its value, whether in a table of its own or not. */
  private val TYPE = Regex("""\btype"?\s*=\s*("[^"\n]*"|'[^'\n]*')""")

  /**
   * The `propel.toml` [text] with [build] as the one that its server is to have, and else as it is.
   * Null when it does not name the server in a way that this knows how to change.
   */
  fun withBuild(text: String, build: Long): String? {
    val recipe = PropelTomlReader.read(text)
    val managed = recipe.server.source as? ServerSource.Managed ?: return null
    val wanted = recipe.copy(server = recipe.server.copy(source = managed.copy(build = build)))
    return TYPE.findAll(text)
        .map { text.replaceRange(checkNotNull(it.groups[1]).range, "\"${wanted.server.type}\"") }
        // The others are in a comment, or the type of something else.
        .firstOrNull { reads(it, wanted) }
  }

  private fun reads(text: String, recipe: PropelToml): Boolean =
      try {
        PropelTomlReader.read(text) == recipe
      } catch (_: PropelTomlException) {
        false
      }

  /** [header] becomes a comment at the top, a `#` per line. */
  fun write(recipe: PropelToml, header: String? = null): String =
      listOfNotNull(
              header?.lines()?.joinToString("\n") { "# $it".trimEnd() },
              section(
                  null,
                  "schema" to recipe.schema,
                  "name" to recipe.name,
                  "plugins" to recipe.plugins.map(::plugin).ifEmpty { null },
                  "mods" to recipe.mods.map(::plugin).ifEmpty { null },
              ),
              server(recipe.server),
              section("server.properties", recipe.server.properties),
              section(
                  "server.velocity",
                  listOfNotNull(
                          recipe.server.forwardingSecretFile?.let { "forwarding_secret_file" to it }
                      )
                      .toMap() + recipe.server.velocity,
              ),
              *recipe.files
                  .map {
                    section(
                        "[files]",
                        "src" to it.src,
                        "dest" to it.dest,
                        "if_missing" to it.ifMissing,
                    )
                  }
                  .toTypedArray(),
              section("world", "path" to recipe.world),
              section(
                  "vm",
                  "memory_mib" to recipe.vm.memoryMib,
                  "vcpus" to recipe.vm.vcpus,
                  "run_mib" to recipe.vm.runMib,
                  "tmp_mib" to recipe.vm.tmpMib,
              ),
              section(
                  "java",
                  "heap" to recipe.java.heap,
                  "args" to recipe.java.args.ifEmpty { null },
              ),
              section(
                  "network",
                  "ports" to recipe.network.ports.ifEmpty { null },
                  "egress" to recipe.network.egress,
                  "dns" to recipe.network.dns.ifEmpty { null },
              ),
              snapshot(recipe.snapshot),
              section(
                  "dev",
                  "port" to recipe.dev.port,
                  "mode" to recipe.dev.mode?.toString(),
                  "keep_data" to recipe.dev.keepData.ifEmpty { null },
              ),
          )
          .joinToString("\n\n", postfix = "\n")

  private fun server(server: ServerSpec): String? =
      section(
          "server",
          "type" to server.type,
          "jar" to (server.source as? ServerSource.Jar)?.path,
          "url" to (server.source as? ServerSource.Url)?.url,
          "sha256" to server.sha256,
          "installer" to server.installer,
          "eula" to server.eula,
          "seed_files" to
              server.seedFiles
                  .map { mapOf("dest" to it.dest, "url" to it.url, "sha256" to it.sha256) }
                  .ifEmpty { null },
      )

  private fun snapshot(snapshot: SnapshotSpec): String? =
      section(
          "snapshot",
          "ready" to snapshot.ready,
          "warmup" to snapshot.warmup.map(::warmup).ifEmpty { null },
          "settle" to snapshot.settle?.toString(),
          "prep" to snapshot.prep,
          "max_age" to snapshot.maxAge?.toString(),
          "debug_exec" to snapshot.debugExec,
          "warmup_join" to snapshot.warmupJoin,
          "bake" to snapshot.bake,
          "layers" to snapshot.layers,
      )

  private fun warmup(warmup: Warmup): Map<String, Any> =
      listOfNotNull(
              "line" to warmup.line,
              warmup.expect?.let { "expect" to it },
              warmup.timeout?.let { "timeout" to it.toString() },
          )
          .toMap()

  /** A string where Propel would read the string back as the same source, else a table. */
  private fun plugin(source: PluginSource): Any =
      when (source) {
        is PluginSource.Modrinth ->
            if ('@' !in source.project) "modrinth:${source.project}@${source.version}"
            else
                mapOf(
                    "source" to "modrinth",
                    "project" to source.project,
                    "version" to source.version,
                )
        is PluginSource.Url ->
            mapOf("source" to "url", "url" to source.url, "sha256" to source.sha256)
        is PluginSource.Path ->
            if (':' !in source.path) source.path
            else mapOf("source" to "path", "path" to source.path)
      }

  // ── TOML ────────────────────────────────────────────────────────────

  private fun section(name: String?, vararg values: Pair<String, Any?>): String? =
      section(name, values.mapNotNull { (key, value) -> value?.let { key to it } }.toMap())

  /** A table of the [values] that are set, or null when none is. */
  private fun section(name: String?, values: Map<String, Any>): String? {
    if (values.isEmpty()) return null
    val lines = values.map { (key, value) -> "${key(key)} = ${topLevel(value)}" }
    return (listOfNotNull(name?.let { "[$it]" }) + lines).joinToString("\n")
  }

  /** A list of tables, or a long one, takes a line per element. */
  private fun topLevel(value: Any): String {
    val inline = value(value)
    val perLine =
        value is List<*> &&
            value.isNotEmpty() &&
            (value.any { it is Map<*, *> } || inline.length > MAX_INLINE_LIST)
    return if (perLine) {
      value.joinToString(",\n", "[\n", ",\n]") { "  ${value(it!!)}" }
    } else {
      inline
    }
  }

  private fun value(value: Any): String =
      when (value) {
        is String -> string(value)
        is List<*> -> value.joinToString(", ", "[", "]") { value(it!!) }
        is Map<*, *> ->
            if (value.isEmpty()) "{}"
            else
                value.entries.joinToString(", ", "{ ", " }") { (k, v) ->
                  "${key(k as String)} = ${value(v!!)}"
                }
        else -> value.toString()
      }

  private fun key(key: String): String = if (BARE_KEY.matches(key)) key else string(key)

  private fun string(text: String): String =
      text
          .map { char ->
            when (char) {
              '"' -> "\\\""
              '\\' -> "\\\\"
              '\n' -> "\\n"
              '\t' -> "\\t"
              '\r' -> "\\r"
              else -> if (char < ' ' || char == DELETE) "\\u%04x".format(char.code) else "$char"
            }
          }
          .joinToString("", "\"", "\"")

  private const val MAX_INLINE_LIST = 80
  private const val DELETE = '\u007f'
  private val BARE_KEY = Regex("[A-Za-z0-9_-]+")
}
