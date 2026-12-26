package dev.propelmc.cli.config

import java.io.File
import org.tomlj.Toml
import org.tomlj.TomlTable

/**
 * Reads `propel.toml` as strictly as Propel does, so a mistake is reported here, at once, rather
 * than by a snapshot build: no unknown keys, no defaults guessed, every problem listed.
 *
 * Not checked here: the regular expressions in `[snapshot]`, which are Rust's, and whether the
 * files exist.
 */
object PropelTomlReader {

  /** The project's recipe, or null when it has none. Throws [PropelTomlException]. */
  fun readProject(projectDir: File): PropelToml? {
    val file = File(projectDir, PropelToml.FILE_NAME)
    return if (file.isFile) read(file.readText(), PropelToml.FILE_NAME) else null
  }

  fun read(text: String, origin: String = PropelToml.FILE_NAME): PropelToml {
    val document = Toml.parse(text)
    if (document.hasErrors()) {
      throw PropelTomlException(
          origin,
          document.errors().map { "line ${it.position().line()}: ${it.message}" },
      )
    }
    val problems = mutableListOf<String>()
    val reader = TomlTableReader(document, "", problems)
    val recipe = reader.recipe()
    reader.reportUnknownKeys()
    if (recipe != null && problems.isEmpty()) problems += PropelTomlRules.problems(recipe)
    if (recipe == null || problems.isNotEmpty()) throw PropelTomlException(origin, problems)
    return recipe
  }

  private fun TomlTableReader.recipe(): PropelToml? {
    if (!has("server")) problem("server", "missing: the recipe names no server")
    val server = table("server") { ServerSection(server(), plugins("plugins"), plugins("mods")) }
    val plugins = topLevelOr("plugins", server?.plugins)
    val mods = topLevelOr("mods", server?.mods)
    val rest =
        PropelToml(
            server = server?.spec ?: ServerSpec("", ServerSource.Managed("")),
            schema = integer("schema"),
            name = string("name"),
            plugins = plugins,
            mods = mods,
            files = tables("files") { fileCopy() },
            world = table("world") { requiredString("path") },
            vm =
                table("vm") {
                  VmSpec(
                      integer("memory_mib"),
                      integer("vcpus"),
                      integer("run_mib"),
                      integer("tmp_mib"),
                  )
                } ?: VmSpec(),
            java = table("java") { JavaSpec(string("heap"), strings("args")) } ?: JavaSpec(),
            network =
                table("network") {
                  NetworkSpec(integers("ports"), string("egress"), strings("dns"))
                } ?: NetworkSpec(),
            snapshot = table("snapshot") { snapshot() } ?: SnapshotSpec(),
            dev = table("dev") { dev() } ?: DevSpec(),
        )
    return rest.takeIf { server?.spec != null }
  }

  /** `plugins` and `mods` may be written under `[server]` too, but not in both places. */
  private class ServerSection(
      val spec: ServerSpec?,
      val plugins: List<PluginSource>?,
      val mods: List<PluginSource>?,
  )

  private fun TomlTableReader.topLevelOr(
      key: String,
      underServer: List<PluginSource>?,
  ): List<PluginSource> {
    val here = plugins(key)
    if (here != null && underServer != null) {
      problem(key, "given both under [server] and at the top level; keep one")
    }
    return here ?: underServer.orEmpty()
  }

  // ── [server] ────────────────────────────────────────────────────────

  private fun TomlTableReader.server(): ServerSpec? {
    val type = if (refuseOldKeys()) null else requiredString("type")
    val jar = string("jar")
    val url = string("url")
    if (jar != null && url != null) problem("url", "give either jar or url, not both")
    val parsed = type?.let { serverType(it, custom = has("jar") || has("url")) }
    val source = parsed?.second ?: jar?.let(ServerSource::Jar) ?: url?.let(ServerSource::Url)

    val velocity = table("velocity") { string(SECRET_FILE) to everything().minus(SECRET_FILE) }
    val spec =
        ServerSpec(
            software = parsed?.first.orEmpty(),
            source = source ?: ServerSource.Managed(""),
            sha256 = string("sha256"),
            installer = string("installer"),
            eula = boolean("eula"),
            properties = table("properties") { properties() }.orEmpty(),
            velocity = velocity?.second.orEmpty(),
            forwardingSecretFile = velocity?.first,
            seedFiles = tables("seed_files") { seedFile() },
        )
    return spec.takeIf { parsed != null && source != null }
  }

  /**
   * `<software>@<version>[#<build>|+<loader>]`, or a bare `<software>` beside a [custom] jar, for
   * which the source is null.
   */
  private fun TomlTableReader.serverType(
      type: String,
      custom: Boolean,
  ): Pair<String, ServerSource.Managed?>? {
    val software = type.substringBefore('@')
    val version = type.substringAfter('@', "")
    val problem =
        when {
          custom && '@' in type ->
              "\"$type\": a custom jar (jar or url) takes a bare type, one of " +
                  ServerSpec.CUSTOM.joinToString()
          custom -> null
          software.isEmpty() -> "\"$type\": the server software is missing ($TYPE_EXAMPLE)"
          software !in ServerSpec.MANAGED + ServerSpec.VANILLA ->
              "unknown server software \"$software\"; expected one of " +
                  (ServerSpec.MANAGED + ServerSpec.VANILLA).joinToString()
          software == ServerSpec.VANILLA ->
              "\"$type\" needs a custom jar: type = \"vanilla\" with jar, or url and sha256"
          version.isEmpty() -> "\"$type\" needs a version ($TYPE_EXAMPLE)"
          else -> null
        }
    if (problem != null) return null.also { problem("type", problem) }
    return if (custom) software to null else managed(type, version)?.let { software to it }
  }

  private fun TomlTableReader.managed(type: String, version: String): ServerSource.Managed? {
    val build = version.substringAfter('#', "")
    val loader = version.substringBefore('#').substringAfter('+', "")
    return when {
      '#' in version && (build.toUIntOrNull() ?: 0u) == 0u || build.startsWith("+") ->
          null.also { problem("type", "\"$type\": the build after '#' must be a number from 1 up") }
      '#' in version -> ServerSource.Managed(version.substringBefore('#'), build = build.toLong())
      '+' in version && loader.isEmpty() ->
          null.also { problem("type", "\"$type\": the loader after '+' is missing") }
      '+' in version -> ServerSource.Managed(version.substringBefore('+'), loader = loader)
      else -> ServerSource.Managed(version)
    }
  }

  /** The spelling before the one `type` string, answered with what replaces it. */
  private fun TomlTableReader.refuseOldKeys(): Boolean {
    val old = listOf("paper", "version", "build").filter { has(it) }
    if (old.isEmpty()) return false
    val values = old.associateWith { checkNotNull(value(it)) }
    val type = string("type")
    val software = if ("paper" in values || type == null) "paper" else type.substringBefore('@')
    val version = (values["paper"] ?: values["version"] ?: "<version>").toString()
    val build = values["build"]?.let { "#$it" }.orEmpty().takeIf { '#' !in version }.orEmpty()
    problem(
        old.first(),
        "no longer supported; the server is one string now: type = \"$software@$version$build\"",
    )
    return true
  }

  private fun TomlTableReader.properties(): Map<String, Any> =
      everything().filter { (key, value) ->
        val supported = value is Boolean || value is Long || value is String
        if (!supported) problem(key, "must be a string, an integer, true or false")
        supported
      }

  private fun TomlTableReader.seedFile(): SeedFile? {
    val dest = requiredString("dest")
    val url = requiredString("url")
    val sha256 = requiredString("sha256")
    return if (dest != null && url != null && sha256 != null) SeedFile(dest, url, sha256) else null
  }

  // ── plugins, files ──────────────────────────────────────────────────

  /** The list at [key], or null when there is none. */
  private fun TomlTableReader.plugins(key: String): List<PluginSource>? {
    val elements = elements(key)
    if (!has(key)) return null
    return elements.mapIndexedNotNull { i, element ->
      when (element) {
        is String -> plugin(element) { problem(key, "[$i] \"$element\": $it") }
        is TomlTable -> read(element, "$key[$i]") { plugin() }
        else -> null.also { problem(key, "[$i]: must be a string or a table") }
      }
    }
  }

  private fun plugin(text: String, problem: (String) -> Unit): PluginSource? {
    val scheme = text.substringBefore(':', "")
    return when {
      scheme == "modrinth" -> {
        val project = text.removePrefix("modrinth:").substringBefore('@')
        val version = text.substringAfter('@', "")
        if (project.isNotEmpty() && version.isNotEmpty()) PluginSource.Modrinth(project, version)
        else null.also { problem("expected modrinth:<project>@<exact version>") }
      }
      text.startsWith("https://") || text.startsWith("http://") ->
          null.also {
            problem("a URL needs its sha256: { source = \"url\", url = \"…\", sha256 = \"…\" }")
          }
      text.isBlank() -> null.also { problem("is empty") }
      // One letter is a Windows drive, which is reported as an absolute path.
      scheme.length > 1 && SCHEME.matches(scheme) ->
          null.also {
            problem("unknown source; expected modrinth:<project>@<version> or a local path")
          }
      else -> PluginSource.Path(text)
    }
  }

  private fun TomlTableReader.plugin(): PluginSource? =
      when (val source = requiredString("source")) {
        "modrinth" -> {
          val project = requiredString("project")
          val version = requiredString("version")
          if (project != null && version != null) PluginSource.Modrinth(project, version) else null
        }
        "url" -> {
          val url = requiredString("url")
          val sha256 = requiredString("sha256")
          if (url != null && sha256 != null) PluginSource.Url(url, sha256) else null
        }
        "path" -> requiredString("path")?.let(PluginSource::Path)
        else -> {
          if (source != null) problem("source", "\"$source\" is not one of modrinth, url, path")
          everything()
          null
        }
      }

  private fun TomlTableReader.fileCopy(): FileCopy? {
    val src = requiredString("src")
    val dest = requiredString("dest")
    val ifMissing = boolean("if_missing")
    return if (src != null && dest != null) FileCopy(src, dest, ifMissing) else null
  }

  // ── [snapshot] ──────────────────────────────────────────────────────

  private fun TomlTableReader.snapshot(): SnapshotSpec =
      SnapshotSpec(
          ready = string("ready"),
          warmup = tables("warmup") { warmup() },
          settle = duration("settle"),
          prep = boolean("prep"),
          maxAge = duration("max_age"),
          debugExec = boolean("debug_exec"),
          warmupJoin = boolean("warmup_join"),
          bake = boolean("bake"),
          layers = boolean("layers"),
      )

  private fun TomlTableReader.warmup(): Warmup? {
    val line = requiredString("line")
    val expect = string("expect")
    val timeout = duration("timeout")
    return line?.let { Warmup(it, expect, timeout) }
  }

  private fun TomlTableReader.duration(key: String): HumanDuration? =
      parsed(key, "a duration (250ms, 20s, 1m30s, 7d)", HumanDuration::parse)

  // ── [dev] ───────────────────────────────────────────────────────────

  private fun TomlTableReader.dev(): DevSpec =
      DevSpec(
          port = integer("port"),
          mode = parsed("mode", RequestedMode.entries.joinToString(" or "), RequestedMode::parse),
          keepData = strings("keep_data"),
      )

  private const val SECRET_FILE = "forwarding_secret_file"
  private const val TYPE_EXAMPLE = "e.g. \"paper@26.3\", or \"paper@26.3#273\" to pin a build"
  private val SCHEME = Regex("[A-Za-z][A-Za-z0-9+.-]*")
}
