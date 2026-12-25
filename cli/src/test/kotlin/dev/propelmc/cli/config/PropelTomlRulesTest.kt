package dev.propelmc.cli.config

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** What Propel refuses in a well-formed recipe (`propel-core`'s `recipe.rs`). */
class PropelTomlRulesTest {

  private val digest = "ab".repeat(32)
  private val paper = ServerSpec("paper", ServerSource.Managed("26.3"), eula = true)
  private val fabric = paper.copy(software = "fabric")
  private val proxy = ServerSpec("velocity", ServerSource.Managed("4.3.1"))
  private val jar = paper.copy(source = ServerSource.Jar("server.jar"))

  private fun accepted(recipe: PropelToml) =
      assertEquals(emptyList<String>(), PropelTomlRules.problems(recipe))

  private fun refused(recipe: PropelToml, vararg fragments: String) {
    val problem =
        PropelTomlRules.problems(recipe).let { it.singleOrNull() ?: error("expected one: $it") }
    fragments.forEach { assertTrue(it in problem, "\"$it\" is not in: $problem") }
  }

  private fun server(server: ServerSpec) = PropelToml(server)

  private fun properties(vararg values: Pair<String, Any>) =
      PropelToml(paper.copy(properties = mapOf(*values)))

  private fun velocity(vararg values: Pair<String, Any>) =
      PropelToml(proxy.copy(velocity = mapOf(*values)))

  private val recipe = PropelToml(paper)

  @Test
  fun `schema and name`() {
    accepted(recipe.copy(schema = 1, name = "a.b_c-1"))
    refused(recipe.copy(schema = 2), "schema", "must be 1")
    refused(recipe.copy(name = "My Server"), "name: \"My Server\"")
    refused(recipe.copy(name = "a".repeat(64)), "name:")
    refused(recipe.copy(name = "snp_1"), "snp_")
  }

  @Test
  fun `the server's source`() {
    accepted(server(jar))
    refused(server(jar.copy(source = ServerSource.Jar("../server.jar"))), "server.jar")
    refused(server(jar.copy(software = "purpur")), "server.type", "paper, vanilla, velocity")
    val url = paper.copy(source = ServerSource.Url("https://x/s.jar"), sha256 = digest)
    accepted(server(url))
    refused(server(url.copy(sha256 = null)), "server.sha256: required")
    refused(server(url.copy(sha256 = "AB")), "server.sha256", "64 lowercase hex")
    refused(server(url.copy(source = ServerSource.Url("ftp://x"))), "server.url", "http(s)")
    refused(server(paper.copy(source = ServerSource.Managed("26 3"))), "is not a version")
  }

  @Test
  fun `Fabric's loader and installer`() {
    accepted(server(fabric.copy(source = ServerSource.Managed("26.3", loader = "0.20.1"))))
    accepted(server(fabric.copy(installer = "1.1.1")))
    refused(server(fabric.copy(source = ServerSource.Managed("26.3", build = 2))), "pin its loader")
    refused(
        server(fabric.copy(source = ServerSource.Managed("26.3", loader = "a b"))),
        "not a Fabric loader",
    )
    refused(server(fabric.copy(installer = "a b")), "server.installer", "not a Fabric installer")
    refused(server(paper.copy(installer = "1.1.1")), "server.installer: only")
    refused(server(paper.copy(source = ServerSource.Managed("26.3", loader = "1"))), "#<build>")
  }

  @Test
  fun `seed files belong to a custom jar`() {
    val seed = SeedFile("cache/a.jar", "https://x/a.jar", digest)
    accepted(server(jar.copy(seedFiles = listOf(seed))))
    refused(server(paper.copy(seedFiles = listOf(seed))), "server.seed_files: only a custom jar")
    refused(server(jar.copy(seedFiles = listOf(seed.copy(url = "x")))), "server.seed_files[0].url")
    refused(
        server(jar.copy(seedFiles = listOf(seed.copy(sha256 = "x")))),
        "server.seed_files[0].sha256",
    )
    refused(
        server(jar.copy(seedFiles = listOf(seed, seed.copy(dest = "./cache//a.jar")))),
        "server.seed_files[1].dest: duplicate \"cache/a.jar\"",
    )
  }

  @Test
  fun `the EULA is never implied`() {
    refused(server(paper.copy(eula = null)), "server.eula: missing", "never implies")
    // Refused by a build, not by the recipe: `propel init` writes it.
    accepted(server(paper.copy(eula = false)))
  }

  @Test
  fun `server properties`() {
    accepted(properties("level-name" to "arena", "view-distance" to 6L))
    refused(properties("server-port" to 25566L), "server-port")
    refused(properties("max-world-size" to (1L shl 53)), "out of range")
    for (name in listOf("a/b", "..", ".", "", "a\\b")) {
      refused(properties("level-name" to name), "must be one directory name")
    }
    refused(properties("level-name" to "plugins"), "the server's own")
  }

  @Test
  fun `a proxy has no Minecraft settings`() {
    accepted(server(proxy))
    refused(server(proxy.copy(eula = true)), "server.eula: Velocity has no EULA")
    refused(server(proxy.copy(properties = mapOf("a" to "b"))), "server.properties: Velocity")
    refused(server(proxy).copy(world = "w"), "world: Velocity")
    refused(server(paper.copy(velocity = mapOf("motd" to "x"))), "only a velocity proxy")
    refused(server(paper.copy(forwardingSecretFile = "s")), "only a velocity proxy")
    refused(server(proxy.copy(forwardingSecretFile = "/s")), "forwarding_secret_file")
  }

  @Test
  fun `velocity values`() {
    accepted(
        velocity(
            "motd" to "x",
            "ratio" to 0.5,
            "on" to true,
            "servers" to mapOf("try" to listOf("a"), "a" to "h:1"),
        )
    )
    for (key in listOf("bind", "forwarding-secret-file", "forwarding-secret", "config-version")) {
      refused(velocity(key to "x"), "server.velocity.$key: set by Propel")
    }
    refused(velocity("try" to listOf("a")), "[server.velocity.servers]")
    refused(velocity("a" to mapOf("b" to listOf(1L shl 53))), "server.velocity.a.b[0]")
    refused(velocity("a" to Double.NaN), "finite")
    refused(velocity("a" to java.time.LocalDate.EPOCH), "a date or time")
  }

  @Test
  fun `plugins and mods go to the servers that load them`() {
    val source = listOf(PluginSource.Path("a.jar"))
    accepted(recipe.copy(plugins = source))
    accepted(server(proxy).copy(plugins = source))
    accepted(server(fabric).copy(mods = source))
    refused(recipe.copy(mods = source), "mods: only fabric")
    refused(server(fabric).copy(plugins = source), "use mods = […]")
    refused(
        server(jar.copy(software = "vanilla")).copy(plugins = source),
        "vanilla loads no plugins",
    )
  }

  @Test
  fun `plugin sources`() {
    fun refusedPlugin(source: PluginSource, fragment: String) =
        refused(recipe.copy(plugins = listOf(source)), fragment)

    refusedPlugin(PluginSource.Modrinth("", "1"), "plugins[0]: modrinth needs")
    refusedPlugin(PluginSource.Modrinth("x", " "), "plugins[0]: modrinth needs")
    refusedPlugin(PluginSource.Url("x", digest), "plugins[0].url")
    refusedPlugin(PluginSource.Url("https://x", "x"), "plugins[0].sha256")
    refusedPlugin(PluginSource.Path(""), "must not be empty")
    refusedPlugin(
        PluginSource.Path("../Bank/build/Bank.jar"),
        "plugins[0].path: \"../Bank/build/Bank.jar\" is outside the project. " +
            "Have the build that makes the jar put it into this project",
    )
    // It may well be inside.
    for (absolute in listOf("/srv/shop/libs/Bank.jar", "C:/shop/Bank.jar", "\\\\nas\\Bank.jar")) {
      refusedPlugin(
          PluginSource.Path(absolute),
          "plugins[0].path: \"$absolute\" must be a path relative to the project",
      )
    }
    refused(
        server(fabric).copy(mods = listOf(PluginSource.Path("/a.jar"))),
        "mods[0].path",
    )
  }

  @Test
  fun `copied files`() {
    fun copies(vararg destinations: String) =
        recipe.copy(files = destinations.map { FileCopy("a", it) })

    accepted(copies("plugins/X/config.yml", "bukkit.yml"))
    refused(recipe.copy(files = listOf(FileCopy("../a", "b"))), "files[0].src")
    refused(copies("../b"), "files[0].dest", "inside the server directory")
    refused(copies("a\\b"), "files[0].dest")
    for (dest in listOf("eula.txt", "./server.properties", ".propel/x", "paper.jar")) {
      refused(copies(dest), "is written by Propel")
    }
    accepted(copies(".propel-dev/x", "velocity.toml.bak"))
    refused(copies("a", "./a/"), "files[1].dest: duplicate \"a\"")
    refused(recipe.copy(world = "../w"), "world.path")
  }

  @Test
  fun `the VM's shape`() {
    accepted(recipe.copy(vm = VmSpec(512, 1, 64, 16)))
    refused(recipe.copy(vm = VmSpec(memoryMib = 511)), "vm.memory_mib")
    refused(recipe.copy(vm = VmSpec(memoryMib = 513)), "must be even")
    refused(recipe.copy(vm = VmSpec(vcpus = 0)), "vm.vcpus")
    refused(recipe.copy(vm = VmSpec(vcpus = 65)), "vm.vcpus")
    refused(recipe.copy(vm = VmSpec(runMib = 63)), "vm.run_mib")
    refused(recipe.copy(vm = VmSpec(tmpMib = 15)), "vm.tmp_mib")
  }

  @Test
  fun `the heap is a size below the VM's memory`() {
    fun heap(heap: String, memoryMib: Long? = null) =
        recipe.copy(vm = VmSpec(memoryMib = memoryMib), java = JavaSpec(heap = heap))

    accepted(heap("1G"))
    accepted(heap("1536m"))
    accepted(heap("3g", memoryMib = 4096))
    for (size in listOf("1", "1K", "1.5G", "0G", "99999999999G", "4294967295G")) {
      refused(heap(size), "java.heap: \"$size\" is not a size")
    }
    refused(heap("2G"), "must be smaller than vm.memory_mib (2048 MiB)")
  }

  @Test
  fun `JVM flags Propel owns or that break a restore`() {
    assertNull(JavaArgs.problem("-Dfoo=bar"))
    assertNull(JavaArgs.problem("-XX:+UseG1GC"))
    assertNull(JavaArgs.problem("-javaagent:/srv/server/.propel-dev/propel-dev-agent.jar=a.b"))
    for (flag in
        listOf(
            "-Xmx2G",
            "-Xms1G",
            " -XX:MaxHeapSize=1g",
            "-XX:+UseZGC",
            "-XX:+AlwaysPreTouch",
            "-XX:G1PeriodicGCInterval=1",
            "-Djava.security.properties=x",
            "-javaagent:/x/propel-guard-agent.jar",
            "-javaagent:/x/propel-renew-agent.jar=/run/a.sock",
            "-javaagent:/opt/propel/propel-load-agent.jar=/run/propel-load.sock",
            "foo",
        )) {
      assertNotNull(JavaArgs.problem(flag), flag)
    }
    refused(
        recipe.copy(java = JavaSpec(args = listOf("-Da=b", "-Xmx1G"))),
        "java.args[1] \"-Xmx1G\"",
    )
  }

  @Test
  fun `the network`() {
    fun ports(vararg ports: Long) = recipe.copy(network = NetworkSpec(ports = ports.toList()))
    fun dns(address: String) = recipe.copy(network = NetworkSpec(dns = listOf(address)))

    accepted(ports(1, 65535))
    refused(ports(25565), "the game port")
    refused(ports(0), "is not a port")
    refused(ports(65536), "is not a port")
    refused(ports(80, 80), "duplicate 80")
    accepted(ports(*(1L..19L).toList().toLongArray()))
    refused(ports(*(1L..20L).toList().toLongArray()), "at most 19")
    accepted(recipe.copy(network = NetworkSpec(egress = "nat")))
    refused(recipe.copy(network = NetworkSpec(egress = "all")), "network.egress")

    for (address in
        listOf(
            "1.1.1.1",
            "198.18.0.53",
            "100.128.0.1",
            "172.32.0.1",
            "192.0.1.1",
            "168.63.129.17",
            "169.1.1.1",
            "223.0.0.1",
        )) {
      accepted(dns(address))
    }
    for (address in listOf("1.1.1", "1.1.1.256", "1.1.1.01", "dns.example", "::1")) {
      refused(dns(address), "is not an IPv4 address")
    }
    for (address in
        listOf(
            "0.0.0.0",
            "10.0.0.1",
            "127.0.0.1",
            "100.64.0.1",
            "169.254.169.254",
            "172.16.0.1",
            "192.168.1.1",
            "192.0.0.8",
            "168.63.129.16",
            "224.0.0.1",
            "255.255.255.255",
        )) {
      refused(dns(address), "is not a public address")
    }
  }

  @Test
  fun `the snapshot`() {
    fun snapshot(snapshot: SnapshotSpec) = recipe.copy(snapshot = snapshot)
    fun warmup(warmup: Warmup) = snapshot(SnapshotSpec(warmup = listOf(warmup)))

    accepted(snapshot(SnapshotSpec(ready = "log:Done", maxAge = HumanDuration(60_000))))
    refused(snapshot(SnapshotSpec(ready = "log:")), "snapshot.ready")
    refused(snapshot(SnapshotSpec(ready = "ping")), "snapshot.ready")
    refused(snapshot(SnapshotSpec(maxAge = HumanDuration(59_999))), "at least 1m")
    refused(snapshot(SnapshotSpec(settle = HumanDuration(1L shl 53))), "too long")
    refused(warmup(Warmup(" ")), "snapshot.warmup[0].line")
    refused(warmup(Warmup("a\nb")), "one console line")
    refused(warmup(Warmup("a", timeout = HumanDuration(0))), "more than 0")
  }

  @Test
  fun `the warmup join needs a server that lets it in`() {
    val join = SnapshotSpec(warmupJoin = true)
    accepted(recipe.copy(snapshot = join))
    accepted(properties("online-mode" to false).copy(snapshot = join))
    accepted(properties("online-mode" to "no").copy(snapshot = join))
    refused(properties("online-mode" to true).copy(snapshot = join), "online-mode")
    refused(properties("online-mode" to " TRUE").copy(snapshot = join), "online-mode")
    refused(server(proxy).copy(snapshot = join), "snapshot.warmup_join: Velocity")
    accepted(properties("online-mode" to true).copy(snapshot = SnapshotSpec(warmupJoin = false)))
  }
}
