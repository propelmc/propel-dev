package dev.propelmc.cli.server

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.propelmc.cli.config.DevWorld
import dev.propelmc.cli.config.FileCopy
import dev.propelmc.cli.config.ModeSelection
import dev.propelmc.cli.config.PluginSource
import dev.propelmc.cli.config.PropelToml
import dev.propelmc.cli.config.PropelTomlReader
import dev.propelmc.cli.config.ReloadMode
import dev.propelmc.cli.config.ServerSource
import dev.propelmc.cli.config.ServerSpec
import dev.propelmc.cli.gradle.ProjectMetadata
import dev.propelmc.cli.propel.Blob
import dev.propelmc.cli.propel.BuildProgress
import dev.propelmc.cli.propel.PropelApiException
import dev.propelmc.cli.propel.PropelClient
import dev.propelmc.cli.testing.FakePropelDaemon
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.jar.JarInputStream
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

  private val daemon = FakePropelDaemon.tcp { request ->
    val name = request.headers["propel-sha256"] ?: request.path.substringAfterLast('/')
    val sha256 = name.removePrefix("sha256:")
    when (request.method) {
      "HEAD" -> FakePropelDaemon.raw(ByteArray(0), if (stored.containsKey(sha256)) 200 else 404)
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
          paperApiVersion = "26.3",
          mainClass = "com.acme.shop.Shop",
          pluginName = "Shop",
          projectDir = "/p",
          version = "1.0.0",
          depend = listOf("Vault"),
          softdepend = listOf("LuckPerms", "Vault"),
      )
  private val dynamic = ModeSelection(ReloadMode.DYNAMIC, null, instant = true)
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

  private fun prepare(recipe: PropelToml = this.recipe, selection: ModeSelection = dynamic) =
      BaseSnapshotPreparer(project, client, embedded)
          .prepare(recipe, metadata, selection, progress::add)

  /** The body of the one request for a snapshot. */
  private fun request(): JsonObject =
      JsonParser.parseString(daemon.requests.single { it.path == "/v1/snapshots" }.text)
          .asJsonObject

  private fun JsonObject.sentRecipe() = PropelTomlReader.read(get("recipe").asString)

  private fun companionSent(): ByteArray {
    val inputs = request().getAsJsonObject("inputs").getAsJsonObject("plugins")
    val jar = inputs.entrySet().map { it.value.asJsonArray.single().asJsonObject }.last()
    assertEquals("propel-dev-companion.jar", jar.get("name").asString)
    return stored.getValue(jar.get("sha256").asString)
  }

  private fun pluginYml(jar: ByteArray): String =
      JarInputStream(jar.inputStream()).use { input ->
        generateSequence { input.nextJarEntry }.first { it.name == "plugin.yml" }
        input.readBytes().decodeToString()
      }

  // ── A dynamic session ───────────────────────────────────────────────

  @Test
  fun `uploads the companion and the agent and builds the snapshot with them`() {
    val base = prepare()

    assertTrue(base.snapshot.id.isNotEmpty())
    assertEquals(DevWorld("world", null, emptyMap()), base.devWorld)
    val agent = request().getAsJsonObject("inputs").getAsJsonObject("files").get("0").asString
    assertArrayEquals(embedded.agent, stored[agent])
    assertEquals(2, stored.size)
    val sent = request().sentRecipe()
    assertEquals(
        listOf(PluginSource.Path(".propel/session/propel-dev-companion.jar")),
        sent.plugins,
    )
    assertTrue(7173L in sent.network.ports)
    assertFalse(Files.exists(project.resolve(".propel")), "nothing is written to the project")
  }

  @Test
  fun `the companion takes over the plugin's dependencies, none of them required`() {
    prepare()

    val yml = pluginYml(companionSent())
    assertTrue(yml.contains("softdepend: [Vault, LuckPerms]"), yml)
    assertFalse(yml.contains("\ndepend:"), yml)
  }

  @Test
  fun `for a plugin that builds on no other, the companion stays as it is`() {
    metadata = metadata.copy(depend = emptyList(), softdepend = emptyList())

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
    assertEquals(setOf("0", "1"), inputs.getAsJsonObject("files").keySet())
    assertEquals("a: 1", stored[Blob.of("a: 1".toByteArray()).sha256]!!.decodeToString())
    assertEquals("world", base.devWorld!!.seedPath)
    assertNull(inputs.get("world"), "the dev world comes later, from the CLI")
  }

  @Test
  fun `tells what it uploads and then what Propel does`() {
    prepare()

    val (uploads, steps) = progress.partition { it.phase == BaseSnapshotPreparer.UPLOAD }
    assertEquals(2, uploads.size)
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
    assertFalse(progress.any { it.phase == BaseSnapshotPreparer.UPLOAD })
    val requests = daemon.requests.filter { it.path == "/v1/snapshots" }.map { it.text }
    assertEquals(requests[0], requests[1], "or Propel would build another snapshot")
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

    val base = prepare(selection = ModeSelection(ReloadMode.NATIVE, "reason", instant = true))

    assertNull(base.devWorld)
    assertTrue(pluginYml(companionSent()).contains("softdepend: [Vault, LuckPerms]"))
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
