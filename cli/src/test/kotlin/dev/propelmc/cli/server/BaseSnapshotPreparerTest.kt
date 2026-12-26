package dev.propelmc.cli.server

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.propelmc.cli.config.DevSpec
import dev.propelmc.cli.config.DevWorld
import dev.propelmc.cli.config.FileCopy
import dev.propelmc.cli.config.ModeSelection
import dev.propelmc.cli.config.NetworkSpec
import dev.propelmc.cli.config.PluginSource
import dev.propelmc.cli.config.PropelToml
import dev.propelmc.cli.config.PropelTomlReader
import dev.propelmc.cli.config.ReloadMode
import dev.propelmc.cli.config.RequestedMode
import dev.propelmc.cli.config.ServerSource
import dev.propelmc.cli.config.ServerSpec
import dev.propelmc.cli.config.SnapshotSpec
import dev.propelmc.cli.config.SnapshotTuning
import dev.propelmc.cli.gradle.ProjectMetadata
import dev.propelmc.cli.propel.Blob
import dev.propelmc.cli.propel.BuildProgress
import dev.propelmc.cli.propel.PropelApiException
import dev.propelmc.cli.propel.PropelClient
import dev.propelmc.cli.testing.FakePropelDaemon
import dev.propelmc.cli.testing.jarBytes
import dev.propelmc.cli.testing.writeJar
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/** [BaseSnapshotPreparer] against a daemon that stores blobs and answers a build as Propel did. */
class BaseSnapshotPreparerTest {

  @TempDir lateinit var project: Path
  private val stored = ConcurrentHashMap<String, ByteArray>()
  private var build = "build-fresh.ndjson"
  private var resolved = ""

  private val daemon = FakePropelDaemon.tcp { request ->
    val name = request.headers["propel-sha256"] ?: request.path.substringAfterLast('/')
    val sha256 = name.removePrefix("sha256:")
    when (request.method) {
      "HEAD" -> FakePropelDaemon.raw(ByteArray(0), if (stored.containsKey(sha256)) 200 else 404)
      "GET" if request.path == "/v1/health" ->
          FakePropelDaemon.json(FakePropelDaemon.fixture("health-firecracker.json"))
      "GET" -> FakePropelDaemon.raw(stored.getValue(sha256))
      "POST" if request.path == "/v1/plugins/resolve" -> FakePropelDaemon.json(resolved)
      "POST" if request.path.startsWith("/v1/blobs") -> {
        stored[sha256] = request.body
        FakePropelDaemon.json("""{"sha256":"$sha256","bytes":${request.body.size}}""")
      }
      else -> FakePropelDaemon.ndjson { write -> write(FakePropelDaemon.fixture(build)) }
    }
  }
  private val client = PropelClient(daemon.target, token = null)
  private val embedded = EmbeddedJars.load()

  private var metadata =
      ProjectMetadata(
          jarPath = "build/libs/shop-1.0.0.jar",
          paperVersion = "26.3",
          mainClass = "com.acme.shop.Shop",
          pluginName = "Shop",
          version = "1.0.0",
          depend = listOf("Vault"),
          softdepend = listOf("LuckPerms", "Vault"),
      )
  private val dynamic = ModeSelection(ReloadMode.DYNAMIC, null, instant = true)
  private val native = ModeSelection(ReloadMode.NATIVE, "reason", instant = true)
  private val recipe = PropelToml(ServerSpec("paper", ServerSource.Managed("26.3"), eula = true))

  @AfterEach
  fun tearDown() {
    client.close()
    daemon.close()
  }

  private fun write(path: String, text: String) {
    val file = project.resolve(path)
    Files.createDirectories(file.parent)
    Files.writeString(file, text)
  }

  private val progress = mutableListOf<BuildProgress>()
  @TempDir lateinit var cache: Path
  private val servers by lazy { ProjectServers(project, DevCache(cache)) }
  private val preparer by lazy {
    BaseSnapshotPreparer(project, embedded, DevCache(cache), SnapshotTuning())
  }

  private fun prepare(recipe: PropelToml = this.recipe, selection: ModeSelection = dynamic) =
      preparer.prepare(
          client,
          servers.get(client, recipe, metadata, selection, progress::add),
          progress::add,
      )

  private fun remembered(recipe: PropelToml = this.recipe, selection: ModeSelection = dynamic) =
      servers.remembered(recipe, metadata, selection)?.let(preparer::remembered)

  /** The body of the one request for a snapshot. */
  private fun request(): JsonObject =
      JsonParser.parseString(daemon.requests.single { it.path == "/v1/snapshots" }.text)
          .asJsonObject

  private fun JsonObject.sentRecipe() = PropelTomlReader.read(get("recipe").asString)

  /** What was sent for the server to have at [dest]. */
  private fun sentFile(dest: String): ByteArray {
    val index = request().sentRecipe().files.indexOfFirst { it.dest == dest }
    val files = request().getAsJsonObject("inputs").getAsJsonObject("files")
    return stored.getValue(files.get("$index").asString)
  }

  private fun companionSent(): ByteArray {
    val inputs = request().getAsJsonObject("inputs").getAsJsonObject("plugins")
    val jar = inputs.entrySet().map { it.value.asJsonArray.single().asJsonObject }.last()
    assertEquals("propel-dev-companion.jar", jar.get("name").asString)
    return stored.getValue(jar.get("sha256").asString)
  }

  // ── A dynamic session ───────────────────────────────────────────────

  @Test
  fun `uploads the companion and the agent and builds the snapshot with them`() {
    val base = prepare()

    assertTrue(base.snapshot.id.isNotEmpty())
    assertEquals(DevWorld("world", null, emptyMap()), base.devWorld)
    assertArrayEquals(embedded.agent, sentFile(".propel-dev/propel-dev-agent.jar"))
    assertEquals(3, stored.size, "and the list of the plugins that wait")
    val sent = request().sentRecipe()
    assertEquals(
        listOf(PluginSource.Path(".propel/session/propel-dev-companion.jar")),
        sent.plugins,
    )
    assertTrue(7173L in sent.network.ports)
    assertFalse(Files.exists(project.resolve(".propel")), "nothing is written to the project")
  }

  @Test
  fun `the companion is the same for every project`() {
    prepare()

    assertArrayEquals(embedded.companion, companionSent())
  }

  @Test
  fun `the recipe's own inputs are uploaded beside them`() {
    write("config/shop.yml", "a: 1")
    write("world/level.dat", "level")

    val base =
        prepare(
            recipe.copy(
                files = listOf(FileCopy("config/shop.yml", "plugins/Shop/config.yml")),
                world = "world",
            )
        )

    val inputs = request().getAsJsonObject("inputs")
    assertEquals(setOf("0", "1", "2"), inputs.getAsJsonObject("files").keySet())
    assertEquals("a: 1", stored[Blob.of("a: 1".toByteArray()).sha256]!!.decodeToString())
    assertEquals("world", base.devWorld!!.seedPath)
    assertNull(inputs.get("world"), "the dev world comes later, from the CLI")
  }

  @Test
  fun `tells what it uploads and then what Propel does`() {
    prepare()

    val (uploads, steps) = progress.partition { it.phase == SnapshotOrder.UPLOAD }
    assertEquals(3, uploads.size)
    assertTrue(uploads[0].msg!!.startsWith("propel-dev-companion.jar ("), "$uploads")
    assertEquals(progress, uploads + steps)
    assertTrue(steps.isNotEmpty())
  }

  @Test
  fun `the second time there is nothing to upload`() {
    prepare()
    progress.clear()
    val uploads = daemon.requests.count { it.path.startsWith("/v1/blobs") && it.method == "POST" }
    build = "build-cached.ndjson"

    val base = prepare()

    assertTrue(base.snapshot.cached)
    assertEquals(
        uploads,
        daemon.requests.count { it.path.startsWith("/v1/blobs") && it.method == "POST" },
    )
    assertFalse(progress.any { it.phase == SnapshotOrder.UPLOAD })
    val requests = daemon.requests.filter { it.path == "/v1/snapshots" }.map { it.text }
    assertEquals(requests[0], requests[1], "or Propel would build another snapshot")
  }

  @Test
  fun `a snapshot says by its name whose it is, and another one has another name`() {
    val names = listOf("26.3", "26.2").map { nameOf(ServerSource.Managed(it)) }
    assertEquals(2, names.toSet().size)
    for (name in names) assertTrue(Regex("dev-[0-9a-f]{16}").matches(name), name)
  }

  /** Propel has the same snapshot for these, but only gives it to who asks for it by its name. */
  @Test
  fun `what only pins the server doesn't change the name`() {
    val name = nameOf(ServerSource.Managed("26.3"))
    assertEquals(name, nameOf(ServerSource.Managed("26.3", build = 273)))
    assertEquals(name, nameOf(ServerSource.Managed("26.3", loader = "0.20.1")))
    assertEquals(name, nameOf(ServerSource.Managed("26.3"), lock = "version = 1\n"))
  }

  @Test
  fun `what is for sessions alone never gets to Propel, and another port has the same snapshot`() {
    prepare()
    prepare(recipe.copy(dev = DevSpec(25580, RequestedMode.NATIVE, listOf("Maps"))))
    val asked = daemon.requests.filter { it.path == "/v1/snapshots" }.map { it.text }
    assertEquals(listOf(asked[0], asked[0]), asked)
  }

  private fun nameOf(source: ServerSource, lock: String? = null): String {
    val asked = recipe.copy(server = recipe.server.copy(source = source))
    SnapshotOrder.of(project, asked, lock, byteArrayOf(), byteArrayOf()).build(
        client,
        isRefresh = false,
    ) {}
    val request = daemon.requests.last { it.path == "/v1/snapshots" }
    return JsonParser.parseString(request.text).asJsonObject.get("name").asString
  }

  // ── The plugins that wait ───────────────────────────────────────────

  private val list = ".propel-dev/waiting/plugins.json"

  /** Has Propel answer for `modrinth:luckperms@1` with [jar], which it has in its store. */
  private fun publish(jar: ByteArray) {
    val digest = Blob.of(jar).sha256
    stored[digest] = jar
    resolved =
        """{"plugins":[{"filename":"LuckPerms-1.jar","sha256":"sha256:$digest","bytes":1}]}"""
  }

  private val luckperms = PluginSource.Modrinth("luckperms", "1")

  @Test
  fun `the jars that wait are sent with a list that the companion can read`() {
    writeJar(
        project.resolve("libs/Vault.jar").toFile(),
        "plugin.yml" to "name: Vault\nprovides: [Economy]",
    )
    val jar = jarBytes("plugin.yml" to "name: LuckPerms\ndepend: [Vault]")
    publish(jar)

    prepare(recipe.copy(plugins = listOf(luckperms, PluginSource.Path("libs/Vault.jar"))))

    assertArrayEquals(jar, sentFile(".propel-dev/waiting/LuckPerms-1.jar"))
    assertArrayEquals(
        Files.readAllBytes(project.resolve("libs/Vault.jar")),
        sentFile(".propel-dev/waiting/Vault.jar"),
    )
    assertEquals(
        """[{"name":"Vault","jar":"Vault.jar","start":"before_plugin","provides":["Economy"]},""" +
            """{"name":"LuckPerms","jar":"LuckPerms-1.jar","start":"before_plugin",""" +
            """"provides":[]}]""",
        sentFile(list).decodeToString(),
    )
    assertEquals(false, request().sentRecipe().snapshot.bake)
    assertEquals("resolve", progress.first().phase)
    assertTrue(progress.none { "LuckPerms" in it.msg.orEmpty() }, "Propel has that one already")
  }

  @Test
  fun `where the jars do not tell who waits, the companion gets to know the project's plugin`() {
    metadata =
        metadata.copy(
            provides = listOf("Market"),
            loadbefore = listOf("Signs_Plus"),
            keepData = listOf("Maps"),
        )

    prepare(recipe.copy(snapshot = SnapshotSpec(bake = true)))

    assertEquals(
        """{"name":"Shop","provides":["Market"],"depend":["Vault"],""" +
            """"softdepend":["LuckPerms","Vault"],"loadbefore":["Signs_Plus"],""" +
            """"keepData":["Maps"]}""",
        sentFile(".propel-dev/waiting/project.json").decodeToString(),
    )
  }

  @Test
  fun `where nobody waits, the list is empty`() {
    prepare()

    assertEquals("[]", sentFile(list).decodeToString())
  }

  @Test
  fun `where the server starts with them, or twice, the jars only tell whose they are, once`() {
    write(metadata.jarPath, "the plugin")
    publish(jarBytes("plugin.yml" to "name: LuckPerms"))
    val recipe = recipe.copy(plugins = listOf(luckperms))
    prepare(recipe, native)
    assertTrue(request().sentRecipe().files.none { it.dest == list })
    assertTrue(luckperms in request().sentRecipe().plugins)
    prepare(recipe, native)
    fun lookups() = progress.count { it.msg == "looking into the plugins" }
    assertEquals(1, lookups())
    prepare(recipe.copy(snapshot = SnapshotSpec(bake = true)))
    assertEquals(1, daemon.requests.count { it.path == "/v1/plugins/resolve" })
    assertEquals(1, lookups(), "nobody waits for anything")
  }

  @Test
  fun `the project's own plugin from elsewhere is never there beside its build`() {
    write(metadata.jarPath, "the plugin")
    publish(jarBytes("plugin.yml" to "name: Shop"))

    prepare(recipe.copy(plugins = listOf(luckperms)), native)

    assertEquals(PluginSource.Path(metadata.jarPath), request().sentRecipe().plugins.first())
  }

  @Test
  fun `a server that starts twice is remembered, whether or not the jars are known`() {
    val twice = recipe.copy(plugins = listOf(luckperms), snapshot = SnapshotSpec(bake = true))
    resolved = """{"plugins":[]}""" // Which tells nothing.
    val base = prepare(twice)
    assertEquals(base.snapshot.id, remembered(twice)!!.idOrName)
  }

  // ── What is known without Propel ────────────────────────────────────

  @Test
  fun `the snapshot of a request is known until anything about it changes`() {
    write("config.yml", "a: 1")
    publish(jarBytes("plugin.yml" to "name: LuckPerms"))
    val recipe =
        recipe.copy(
            plugins = listOf(luckperms),
            files = listOf(FileCopy("config.yml", "config/shop.yml")),
        )
    assertNull(remembered(recipe))
    val base = prepare(recipe)
    val asked = daemon.requests.size

    val known = remembered(recipe)!!
    assertEquals(base.snapshot.id, known.idOrName)
    assertEquals(base.devWorld, known.devWorld)

    assertNull(remembered(recipe.copy(network = NetworkSpec(ports = listOf(8123)))))
    assertNull(remembered(recipe, ModeSelection(ReloadMode.NATIVE, null, instant = true)))
    write("config.yml", "a: 2")
    assertNull(remembered(recipe))
    write("config.yml", "a: 1")
    assertEquals(known.digest, remembered(recipe)!!.digest)
    write("propel.lock", "version = 1")
    assertNull(remembered(recipe))
    Files.delete(project.resolve("propel.lock"))
    metadata = metadata.copy(softdepend = emptyList())
    assertNull(remembered(recipe), "nobody waits any more")
    assertEquals(asked, daemon.requests.size)
  }

  // ── The lock ────────────────────────────────────────────────────────

  @Test
  fun `the project's lock is sent along and never written`() {
    write("propel.lock", "version = 1\n")

    prepare()

    assertEquals("version = 1\n", request().get("lock").asString)
    assertFalse(request().get("locked").asBoolean)
    assertEquals("propel.toml", request().get("origin").asString)
    assertEquals("version = 1\n", Files.readString(project.resolve("propel.lock")))
  }

  @Test
  fun `a project without a lock sends none`() {
    prepare()

    assertFalse(request().has("lock"))
    assertFalse(Files.exists(project.resolve("propel.lock")))
  }

  // ── Other modes ─────────────────────────────────────────────────────

  @Test
  fun `a native session bakes the plugin in`() {
    write(metadata.jarPath, "the plugin")

    val base = prepare(selection = native)

    assertNull(base.devWorld)
    assertArrayEquals(embedded.companion, companionSent())
    assertEquals(PluginSource.Path(metadata.jarPath), request().sentRecipe().plugins.first())
  }

  // ── Failures ────────────────────────────────────────────────────────

  @Test
  fun `what Propel refuses comes with its reasons`() {
    build = "build-recipe-invalid.ndjson"

    val e = assertThrows(PropelApiException::class.java) { prepare() }

    assertTrue(e.problems.isNotEmpty())
  }

  @Test
  fun `a file that is missing is found before anything is sent`() {
    assertThrows(LocalInputException::class.java) {
      prepare(recipe.copy(files = listOf(FileCopy("gone.yml", "x.yml"))))
    }

    assertTrue(daemon.requests.isEmpty())
  }
}
