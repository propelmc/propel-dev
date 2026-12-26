package dev.propelmc.cli.config

import java.io.File
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class PropelTomlReaderTest {

  private fun resource(name: String): String =
      checkNotNull(javaClass.getResource("/recipes/$name")) { "no recipe $name" }.readText()

  private fun problems(text: String): List<String> =
      assertThrows(PropelTomlException::class.java) { PropelTomlReader.read(text) }.problems

  /** The one problem of [text], which must mention every one of [fragments]. */
  private fun refused(text: String, vararg fragments: String) {
    val problem = problems(text).let { it.singleOrNull() ?: error("expected one problem: $it") }
    fragments.forEach { assertTrue(it in problem, "\"$it\" is not in: $problem") }
  }

  private val server = "[server]\ntype = \"paper@26.3\"\neula = true\n"

  private val digest = "ab".repeat(32)

  // ── Real recipes ────────────────────────────────────────────────────
  // Propel's own: its documentation's example of every field, and the ones its tests build.

  @Test
  fun `reads the annotated example of Propel's documentation`() {
    assertEquals(
        PropelToml(
            schema = 1,
            name = "lp-demo",
            server =
                ServerSpec(
                    software = "paper",
                    source = ServerSource.Managed("26.3", build = 273),
                    sha256 = "2279e4e07120679c8847eee24565b37494b8189b7fd9f33767a3757f2f041364",
                    eula = true,
                    properties = mapOf("view-distance" to 6L, "level-name" to "world"),
                ),
            plugins =
                listOf(
                    PluginSource.Modrinth("luckperms", "5.5.71"),
                    PluginSource.Url("https://example.org/Foo-1.2.jar", digest),
                    PluginSource.Path("build/libs/my-plugin.jar"),
                ),
            files = listOf(FileCopy("test/LuckPerms/config.yml", "plugins/LuckPerms/config.yml")),
            world = "fixtures/world",
            vm = VmSpec(memoryMib = 2048, vcpus = 2, runMib = 768, tmpMib = 256),
            java = JavaSpec(heap = "1G"),
            network = NetworkSpec(ports = listOf(8123), egress = "none", dns = listOf("1.1.1.1")),
            snapshot =
                SnapshotSpec(
                    ready = "slp",
                    warmup =
                        listOf(
                            Warmup(
                                "lp creategroup base",
                                "successfully created",
                                HumanDuration(10_000),
                            )
                        ),
                    settle = HumanDuration(3_000),
                    prep = true,
                    maxAge = HumanDuration(604_800_000),
                    debugExec = true,
                    warmupJoin = true,
                ),
        ),
        PropelTomlReader.read(resource("annotated.toml")),
    )
  }

  @Test
  fun `reads the recipe of the JUnit example`() {
    assertEquals(
        PropelToml(
            name = "junit-ci",
            server = ServerSpec("paper", ServerSource.Managed("26.3", build = 273), eula = true),
            plugins = listOf(PluginSource.Modrinth("luckperms", "5.5.71")),
            snapshot =
                SnapshotSpec(
                    warmup =
                        listOf(
                            Warmup(
                                "lp creategroup base",
                                "successfully created",
                                HumanDuration(20_000),
                            )
                        )
                ),
        ),
        PropelTomlReader.read(resource("junit-ci.toml")),
    )
  }

  @Test
  fun `reads the smallest real recipe`() {
    assertEquals(
        PropelToml(ServerSpec("paper", ServerSource.Managed("26.3", build = 273), eula = true)),
        PropelTomlReader.read(resource("api-demo.toml")),
    )
  }

  @Test
  fun `reads the recipe of Propel's integration tests`() {
    val recipe = PropelTomlReader.read(resource("it.toml"))

    assertEquals(PluginSource.Path("PropelProbe.jar"), recipe.plugins.last())
    assertEquals(mapOf<String, Any>("level-seed" to "propel-it"), recipe.server.properties)
    assertEquals(NetworkSpec(listOf(8123), "nat", listOf("198.18.0.53")), recipe.network)
    assertEquals(2, recipe.snapshot.warmup.size)
  }

  @Test
  fun `what Propel's examples say survives a round trip`() {
    for (name in listOf("annotated", "junit-ci", "api-demo", "it")) {
      val recipe = PropelTomlReader.read(resource("$name.toml"))
      assertEquals(recipe, PropelTomlReader.read(PropelTomlWriter.write(recipe)), name)
    }
  }

  // ── Files ───────────────────────────────────────────────────────────

  @Test
  fun `a project without a recipe has none`(@TempDir dir: File) {
    assertNull(PropelTomlReader.readProject(dir))
    File(dir, "propel.toml").writeText(server)
    assertEquals("paper@26.3", PropelTomlReader.readProject(dir)?.server?.type)
  }

  @Test
  fun `a syntax error names its line and the file`() {
    val error =
        assertThrows(PropelTomlException::class.java) {
          PropelTomlReader.read("[server]\ntype = paper\n", "propel.toml")
        }
    assertEquals("propel.toml", error.origin)
    assertTrue(error.problems.first().startsWith("line 2:"), "${error.problems}")
    assertTrue(error.message!!.startsWith("propel.toml: line 2:"))
  }

  // ── Strictness ──────────────────────────────────────────────────────

  @Test
  fun `an unknown key is refused in every table`() {
    refused("${server}oops = 1\n", "server.oops (line 4)", "unknown key", "eula")
    refused("oops = 1\n$server", "oops (line 1)", "unknown key")
    for (table in listOf("vm", "java", "network", "snapshot", "dev")) {
      refused("$server[$table]\noops = 1\n", "$table.oops", "unknown key")
    }
    refused("$server[world]\npath = \"w\"\noops = 1\n", "world.oops")
    refused("$server[[files]]\nsrc = \"a\"\ndest = \"b\"\noops = 1\n", "files[0].oops")
    refused(
        "$server[[plugins]]\nsource = \"path\"\npath = \"a.jar\"\noops = 1\n",
        "plugins[0].oops",
    )
    refused("$server[[snapshot.warmup]]\nline = \"x\"\noops = 1\n", "snapshot.warmup[0].oops")
  }

  @Test
  fun `a value of the wrong type is refused, naming the right one`() {
    refused("name = 3\n$server", "name (line 1)", "must be a string")
    refused("$server[vm]\nmemory_mib = \"2G\"\n", "vm.memory_mib", "must be an integer")
    refused("$server[snapshot]\nprep = \"yes\"\n", "snapshot.prep", "must be true or false")
    refused("$server[java]\nargs = \"-Da=b\"\n", "java.args", "must be a list")
    refused("$server[java]\nargs = [1]\n", "java.args", "must be a list of strings")
    refused("$server[network]\nports = [\"1\"]\n", "network.ports", "must be a list of integers")
    refused("vm = 1\n$server", "vm", "must be a table")
    refused("files = [1]\n$server", "files[0]", "must be a table")
    refused("plugins = [1]\n$server", "plugins", "[0]: must be a string or a table")
    refused(
        "$server[server.properties]\nmotd = [1]\n",
        "server.properties.motd",
        "must be a string",
    )
  }

  @Test
  fun `what is always the same for a session`() {
    fun dev(text: String) = PropelTomlReader.read("$server[dev]\n$text").dev
    assertEquals(DevSpec(25580, RequestedMode.NATIVE), dev("port = 25580\nmode = \"native\"\n"))
    assertEquals(DevSpec(mode = RequestedMode.AUTO), dev("mode = \"auto\"\n"))
    assertEquals(
        DevSpec(keepData = listOf("LuckPerms", "Vault")),
        dev("keep_data = [\"LuckPerms\", \"Vault\"]\n"),
    )
    assertEquals(DevSpec(), PropelTomlReader.read(server).dev)
    val noList = "dev.keep_data (line 5): must be a list"
    refused("$server[dev]\nkeep_data = \"LuckPerms\"\n", noList)
    refused("$server[dev]\nkeep_data = [1]\n", "$noList of strings")
    refused("$server[dev]\nmode = \"hot\"\n", "dev.mode (line 5): \"hot\" is not auto or native")
    refused("$server[dev]\nport = \"1\"\n", "dev.port (line 5): must be an integer")
    for (port in listOf(0, -1, 65536)) {
      refused("$server[dev]\nport = $port\n", "dev.port: $port is not a port")
    }
  }

  @Test
  fun `a missing key is named`() {
    refused("name = \"x\"\n", "server: missing")
    refused("[server]\neula = true\n", "server.type: missing")
    refused("[server]\ntype = \"paper@26.3\"\n", "server.eula: missing", "eula = true")
    refused("$server[world]\n", "world.path: missing")
    refused("$server[[files]]\nsrc = \"a\"\n", "files[0].dest: missing")
    refused(
        "$server[[files]]\nsrc = \"a\"\ndest = \"b\"\nif_missing = 1\n",
        "files[0].if_missing",
        "must be true or false",
    )
    refused("$server[[plugins]]\nsource = \"url\"\nurl = \"https://x\"\n", "plugins[0].sha256")
    refused("$server[[plugins]]\nsource = \"modrinth\"\nproject = \"x\"\n", "plugins[0].version")
    refused("$server[[plugins]]\npath = \"x\"\n", "plugins[0].source")
    refused("$server[[snapshot.warmup]]\nexpect = \"x\"\n", "snapshot.warmup[0].line")
  }

  @Test
  fun `every problem is listed, not just the first`() {
    val found = problems("[server]\ntype = \"paper@26.3\"\nfoo = 1\n[vm]\nbar = 2\nvcpus = \"x\"\n")
    assertEquals(3, found.size, "$found")
  }

  @Test
  fun `a duration is checked`() {
    refused("$server[snapshot]\nsettle = \"soon\"\n", "snapshot.settle", "\"soon\"", "20s")
  }

  // ── server type ─────────────────────────────────────────────────────

  private fun typeOf(type: String) =
      PropelTomlReader.read("[server]\ntype = \"$type\"\neula = true\n").server

  @Test
  fun `every way to name a managed server`() {
    assertEquals(ServerSource.Managed("26.3"), typeOf("paper@26.3").source)
    assertEquals(ServerSource.Managed("26.3", build = 273), typeOf("paper@26.3#273").source)
    assertEquals(
        ServerSource.Managed("26.3", loader = "0.20.1"),
        typeOf("fabric@26.3+0.20.1").source,
    )
    for (type in listOf("paper@26.3", "folia@26.3#2", "purpur@1.21.11", "fabric@26.3+0.20.1")) {
      assertEquals(type, typeOf(type).type)
    }
    assertEquals(
        "velocity@4.3.1",
        PropelTomlReader.read("[server]\ntype = \"velocity@4.3.1\"\n").server.type,
    )
  }

  @Test
  fun `a malformed server type says how to write it`() {
    fun refusedType(type: String, vararg fragments: String) =
        refused("[server]\ntype = \"$type\"\neula = true\n", "server.type (line 2)", *fragments)

    refusedType("paper", "needs a version", "paper@26.3")
    refusedType("@26.3", "software is missing")
    refusedType("spigot@26.3", "unknown server software \"spigot\"", "paper, folia")
    refusedType("vanilla@26.3", "needs a custom jar")
    refusedType("paper@26.3#", "must be a number")
    refusedType("paper@26.3#0", "must be a number")
    refusedType("paper@26.3#latest", "must be a number")
    refusedType("paper@26.3#+1", "must be a number")
    refusedType("fabric@26.3+", "loader after '+' is missing")
  }

  @Test
  fun `a custom jar takes a bare type`() {
    val jar = PropelTomlReader.read("[server]\ntype = \"paper\"\njar = \"srv.jar\"\neula = true\n")
    assertEquals(ServerSource.Jar("srv.jar"), jar.server.source)
    assertEquals("paper", jar.server.type)

    val url =
        PropelTomlReader.read(
            "[server]\ntype = \"vanilla\"\nurl = \"https://x/s.jar\"\nsha256 = \"$digest\"\n" +
                "eula = true\n" +
                "seed_files = [ { dest = \"cache/a\", url = \"https://x/a\", sha256 = \"$digest\" } ]\n"
        )
    assertEquals(ServerSource.Url("https://x/s.jar"), url.server.source)
    assertEquals(listOf(SeedFile("cache/a", "https://x/a", digest)), url.server.seedFiles)

    refused("[server]\ntype = \"paper@26.3\"\njar = \"a.jar\"\neula = true\n", "bare type")
    refused(
        "[server]\ntype = \"paper\"\njar = \"a.jar\"\nurl = \"https://x\"\neula = true\n",
        "either jar or url",
    )
    refused(
        "[server]\ntype = \"vanilla\"\njar = \"a.jar\"\neula = true\n" +
            "seed_files = [ { dest = \"cache/a\", url = \"https://x/a\" } ]\n",
        "server.seed_files[0].sha256",
    )
  }

  @Test
  fun `the old spelling is answered with the new one`() {
    refused("[server]\npaper = \"26.3\"\nbuild = 273\neula = true\n", "type = \"paper@26.3#273\"")
    refused("[server]\npaper = \"26.3\"\neula = true\n", "type = \"paper@26.3\"")
    refused(
        "[server]\ntype = \"purpur\"\nversion = \"26.3\"\neula = true\n",
        "type = \"purpur@26.3\"",
    )
    refused("[server]\nbuild = 273\neula = true\n", "type = \"paper@<version>#273\"")
  }

  @Test
  fun `a proxy has its own table, whose values are kept as they are`() {
    val proxy =
        PropelTomlReader.read(
                """
                [server]
                type = "velocity@4.3.1"
                [server.velocity]
                forwarding_secret_file = "secret"
                motd = "hi"
                [server.velocity.servers]
                lobby = "127.0.0.1:1"
                try = ["lobby"]
                """
                    .trimIndent()
            )
            .server
    assertEquals("secret", proxy.forwardingSecretFile)
    assertEquals(
        mapOf(
            "motd" to "hi",
            "servers" to mapOf("lobby" to "127.0.0.1:1", "try" to listOf("lobby")),
        ),
        proxy.velocity,
    )
  }

  // ── plugins ─────────────────────────────────────────────────────────

  private fun pluginsOf(list: String) = PropelTomlReader.read("plugins = [$list]\n$server").plugins

  @Test
  fun `the plugin shorthands`() {
    assertEquals(
        listOf(
            PluginSource.Modrinth("luckperms", "v5.5.71-bukkit"),
            PluginSource.Path("libs/Other.jar"),
            PluginSource.Url("https://x/y.jar", digest),
        ),
        pluginsOf(
            "\"modrinth:luckperms@v5.5.71-bukkit\", \"libs/Other.jar\", " +
                "{ source = \"url\", url = \"https://x/y.jar\", sha256 = \"$digest\" }"
        ),
    )
  }

  @Test
  fun `a plugin string that names nothing exact is refused`() {
    fun refusedPlugin(text: String, fragment: String) =
        refused("plugins = [\"$text\"]\n$server", "[0]", fragment)

    refusedPlugin("modrinth:luckperms", "exact version")
    refusedPlugin("modrinth:@1", "exact version")
    refusedPlugin("https://x/y.jar", "sha256")
    refusedPlugin(" ", "is empty")
    refusedPlugin("hangar:x@1", "unknown source")
    refusedPlugin("C:/x.jar", "must be a path relative to the project")
    refused(
        "$server[[plugins]]\nsource = \"hangar\"\nproject = \"x\"\n",
        "plugins[0].source",
        "\"hangar\" is not one of",
    )
  }

  @Test
  fun `plugins may be written under server, but not twice`() {
    val under = PropelTomlReader.read("${server}plugins = [\"a.jar\"]\n")
    assertEquals(listOf(PluginSource.Path("a.jar")), under.plugins)
    refused("plugins = [\"a.jar\"]\n${server}plugins = [\"b.jar\"]\n", "keep one")

    val fabric = "[server]\ntype = \"fabric@26.3\"\neula = true\nmods = [\"m.jar\"]\n"
    assertEquals(listOf(PluginSource.Path("m.jar")), PropelTomlReader.read(fabric).mods)
  }

  @Test
  fun `the world's name has Propel's default`() {
    assertEquals("world", PropelTomlReader.read(server).levelName)
    assertEquals(
        "arena",
        PropelTomlReader.read("$server[server.properties]\nlevel-name = \"arena\"\n").levelName,
    )
  }

  @Test
  fun `blank paths, oversized vm tmp or run, and exact java flag matches align with Propel`() {
    refused("[server]\ntype = \"paper\"\njar = \"   \"\neula = true\n", "server.jar")
    refused("$server[[files]]\nsrc = \" \"\ndest = \"a.yml\"\n", "files[0].src")
    refused("$server[world]\npath = \" \"\n", "world.path")
    refused("$server[vm]\nrun_mib = 5000000000\n", "vm.run_mib")
    refused("$server[vm]\ntmp_mib = 5000000000\n", "vm.tmp_mib")

    // Exact match on -XX:+AlwaysPreTouch must not reject longer flags sharing its prefix.
    val parsed = PropelTomlReader.read("$server[java]\nargs = [\"-XX:+AlwaysPreTouchStacks\"]\n")
    assertEquals(listOf("-XX:+AlwaysPreTouchStacks"), parsed.java.args)
    refused("$server[java]\nargs = [\"-XX:+AlwaysPreTouch\"]\n", "java.args[0]")
  }
}
