package dev.propelmc.cli.server

import dev.propelmc.cli.config.Layering
import dev.propelmc.cli.config.ModeSelection
import dev.propelmc.cli.config.PropelTomlReader
import dev.propelmc.cli.config.RecipeSynthesizer
import dev.propelmc.cli.config.ReloadMode
import dev.propelmc.cli.config.SnapshotTuning
import dev.propelmc.cli.propel.PropelApiException
import dev.propelmc.cli.propel.PropelClient
import dev.propelmc.cli.propel.PropelUnreachableException
import dev.propelmc.cli.testing.FakeCompanion.Behavior
import dev.propelmc.cli.testing.FakePropelHost
import dev.propelmc.cli.testing.FakePropelHost.Problem
import dev.propelmc.cli.testing.jarBytes
import dev.propelmc.cli.testing.shopMetadata
import dev.propelmc.cli.testing.testJars
import dev.propelmc.cli.testing.writeJar
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import kotlin.concurrent.thread
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/**
 * [BaseSnapshots] and the [LayeredSnapshotPreparer] behind it, without a session around them. What
 * a session makes of them is in `LayeredSessionTest`.
 */
class BaseSnapshotsTest {

  @TempDir lateinit var project: File
  @TempDir lateinit var cacheDir: Path
  private val host = FakePropelHost()
  private val client: PropelClient = host.client()
  private val metadata = shopMetadata().copy(depend = listOf("Carts"))
  private val dynamic = ModeSelection(ReloadMode.DYNAMIC, null, instant = true)
  private val snapshots by lazy { snapshots() }
  private val progress = mutableListOf<String>()

  @BeforeEach
  fun setUp() {
    writeJar(File(project, "libs/Lib.jar"), "plugin.yml" to "name: Lib\nload: STARTUP")
    host.published["modrinth:carts@1"] = "Carts.jar" to jarBytes("plugin.yml" to "name: Carts")
    write("propel.toml", PLUGINS)
  }

  @AfterEach
  fun tearDown() {
    client.close()
    host.close()
  }

  private fun write(path: String, text: String) =
      File(project, path).apply { parentFile.mkdirs() }.writeText(text)

  private fun recipe() = checkNotNull(PropelTomlReader.readProject(project))

  private fun snapshots(
      policy: LayerPolicy = LayerPolicy.ALWAYS,
      cache: DevCache = DevCache(cacheDir),
  ) = BaseSnapshots(project.toPath(), testJars, cache, SnapshotTuning(), policy)

  private fun builder(
      isBeside: Boolean = false,
      installMs: Long = 2_000,
      isForChange: Boolean = false,
  ) =
      Builder(
          "builder",
          isBeside,
          capacityMs = 0,
          readyMs = 2_000,
          connectMs = 500,
          installMs = installMs,
          isForChange = isForChange,
          makeWay = { asked += it?.digest },
      )

  /** The layers 0 that whoever is at work in the background is asked for, or null for none. */
  private val asked = mutableListOf<String?>()

  private fun prepare(
      snapshots: BaseSnapshots = this.snapshots,
      builder: Builder = builder(),
  ): Prepared =
      snapshots.prepare(client, recipe(), metadata, dynamic, builder) {
        progress += "${it.phase}: ${it.msg}"
      }

  /** The snapshot that is looked for first. */
  private fun remembered(snapshots: BaseSnapshots = this.snapshots) =
      snapshots.remembered(recipe(), metadata, dynamic).firstOrNull()

  private fun liveServers() = host.servers.filter { it.isUp }.map { it.name }

  /** That it was built as a whole, and [why], and that nobody was left behind. */
  private fun assertWhole(why: String?, prepared: Prepared) {
    assertFalse(prepared.base.isLayered)
    assertNull(prepared.successor)
    assertEquals(why, prepared.base.notLayered)
    assertEquals(emptyList<String>(), liveServers())
  }

  // ── In layers ───────────────────────────────────────────────────────

  @Test
  fun `the first time there is a server that goes on`() {
    val prepared = prepare()

    assertEquals(listOf("builder"), liveServers())
    assertEquals(host.live!!.id, prepared.successor!!.id)
    val base = prepared.base
    assertEquals("snp_2", base.snapshot.id)
    assertTrue(base.isLayered)
    assertFalse(base.isRemembered)
    assertNull(base.notLayered)
    assertEquals(listOf("Carts"), base.toInstall.map { it.jar.descriptor.name })
    assertEquals("world", base.devWorld!!.name)
    val layers = listOf("plugins: Lib", "checkpoint: taking the snapshot")
    assertEquals(layers, progress.takeLast(2))
    assertNull(host.live!!.metadata!!.get("dev_world"), "another project may want another one")
  }

  @Test
  fun `from then on there is nothing to do, and the name is Propel's to know`() {
    assertNull(remembered(), "nobody knows the bottom layer yet")
    val made = prepare().base
    val known = remembered()!!
    assertTrue(Regex("dev-l1-[0-9a-f]{16}").matches(known.idOrName), known.idOrName)
    assertEquals(made.snapshot.id, snapshots.look(client, known)!!.snapshot.id)

    val calls = host.calls.size
    val again = prepare()
    assertEquals(
        listOf("POST /v1/plugins/resolve", "GET /v1/snapshots/${known.idOrName}"),
        host.calls.drop(calls),
    )
    assertNull(again.successor)
    assertTrue(again.base.isRemembered)
    assertTrue(again.base.isSameAs(made))
  }

  @Test
  fun `it is another one for whatever is in it, and the same for whatever is not`() {
    prepare()
    val first = remembered()!!
    host.published["modrinth:carts@2"] =
        "Carts.jar" to jarBytes("plugin.yml" to "name: Carts\nversion: 2")
    write("propel.toml", PLUGINS.replace("carts@1", "carts@2"))
    prepare()
    assertEquals(first.digest, remembered()!!.digest, "that one waits")

    writeJar(File(project, "libs/Lib.jar"), "plugin.yml" to "name: Lib\nload: STARTUP\nversion: 2")
    assertNotEquals(first.digest, remembered()!!.digest)
    assertNotEquals(first.idOrName, remembered()!!.idOrName)

    write("propel.toml", "$PLUGINS[vm]\nvcpus = 1\n")
    assertNull(remembered(), "a bottom layer that nobody has built")
  }

  @Test
  fun `a project without plugins to load shares the bottom layer itself`() {
    write("propel.toml", SERVER)
    val prepared = prepare()
    assertNull(prepared.successor)
    assertEquals("snp_1", prepared.base.snapshot.id)
    assertTrue(prepared.base.isLayered)
    assertEquals("snp_1", remembered()!!.idOrName)
    assertEquals(1, host.recipes.size)
    assertTrue(prepare().base.isRemembered)
    assertEquals(1, host.recipes.size)
  }

  @Test
  fun `files alone make a layer, too`() {
    write("stats.yml", "enabled: false")
    val files = "[[files]]\nsrc = \"stats.yml\"\ndest = \"plugins/bStats/config.yml\"\n"
    write("propel.toml", "$SERVER$files")
    val prepared = prepare()
    assertNotNull(prepared.successor)
    assertEquals(
        listOf("files/plugins/bStats/config.yml"),
        host.servers.first().companion!!.installed.toList(),
    )
  }

  @Test
  fun `one that Propel called usable and did not restore is made again`() {
    val base = prepare().base
    snapshots.markUnusable(base)
    assertNull(snapshots.look(client, remembered()!!))
    assertEquals("snp_3", prepare().base.snapshot.id)
    assertEquals(1, host.recipes.size, "the bottom one was no part of it")
  }

  @Test
  fun `so is the bottom layer, for which the plugins are not to blame`() {
    prepare()
    host.expire("snp_2")
    host.expire("snp_1")
    host.seemUsable += "snp_1"
    val prepared = prepare()
    assertTrue(prepared.base.isLayered)
    assertEquals("snp_4", prepared.base.snapshot.id)
    assertEquals(2, host.recipes.size)
    assertEquals(listOf("builder"), liveServers())
  }

  @Test
  fun `what is wrong with a new bottom layer is the reason for another way`() {
    host.spawnProblem = Problem("snapshot_stale", "the host changed")
    assertWhole("the host changed", prepare())
    assertEquals(2, host.recipes.size)
  }

  @Test
  fun `and so it is after the second one`() {
    prepare()
    host.expire("snp_2")
    host.expire("snp_1")
    host.seemUsable += "snp_1"
    host.spawnProblem = Problem("snapshot_stale", "the host changed")
    host.servers.forEach { it.end() }
    assertWhole("the host changed", prepare())
    assertEquals(3, host.recipes.size)
  }

  @Test
  fun `one that another session made is no more certain to be there`() {
    prepare()
    host.servers.forEach { it.end() }
    File(cacheDir.toFile(), "snapshots.json").delete()
    val found = prepare(snapshots())
    assertNull(found.successor)
    assertTrue(found.base.isRemembered, "so that it is made again if it is not")
    assertEquals("snp_2", found.base.snapshot.id)
  }

  @Test
  fun `of the project's lock, only the server's part is the bottom layer's`() {
    val server = "version = 1\nrecipe_hash = \"sha256:1\"\n[server]\nbuild = 273\n"
    write("propel.toml", PLUGINS.replace(", \"modrinth:carts@1\"", ""))
    write("propel.lock", "$server[[plugins]]\nproject = \"carts\"\n")
    prepare()
    val lock = host.locks.last()
    assertTrue("build = 273" in lock, lock)
    assertFalse("carts" in lock, lock)
    val known = remembered()!!

    write("propel.lock", "$server[[plugins]]\nproject = \"other\"\n")
    assertEquals(known.idOrName, remembered()!!.idOrName)
    write("propel.lock", server.replace("273", "274"))
    assertNull(remembered(), "another build of Paper is another layer")
  }

  // ── Plugins that download ───────────────────────────────────────────

  /** Has the project use a [version] of a plugin that downloads, beside its own Lib. */
  private fun usePerms(version: Int) {
    val yml = "plugin.yml" to "name: Perms\nversion: $version"
    host.published["modrinth:perms@$version"] =
        "Perms.jar" to jarBytes(yml, "a/Libraries.class" to "https://repo1.maven.org/maven2/")
    write("propel.toml", PLUGINS.replace("carts@1", "perms@$version"))
  }

  @Test
  fun `another version of one that downloads takes another bottom layer, and nobody else's does`() {
    usePerms(1)
    prepare()
    assertTrue("bake = true" in host.recipes.single(), host.recipes.single())
    assertFalse("Lib.jar" in host.recipes.single(), "it has no business where there is a network")

    writeJar(File(project, "libs/Lib.jar"), "plugin.yml" to "name: Lib\nversion: 2")
    assertTrue(prepare().base.isLayered)
    assertEquals(1, host.recipes.size)

    usePerms(2)
    assertNull(remembered())
    assertTrue(prepare().base.isLayered)
    assertEquals(2, host.recipes.size)
    assertEquals(host.recipes[0], host.recipes[1], "only what is in the jar is another")
    assertNotEquals(host.inputs[0], host.inputs[1])
  }

  @Test
  fun `one that could not download is the reason, for this session only`() {
    usePerms(1)
    host.buildProblem = { Problem("boot_failed", "exited 1").takeIf { _ -> "Lib.jar" !in it } }
    val why =
        "Perms did not start where it could download what it needs\n" +
            "Is there a connection to the internet? The next session tries it again"
    assertWhole(why, prepare())
    writeJar(File(project, "libs/Lib.jar"), "plugin.yml" to "name: Lib\nversion: 2")
    assertFalse(prepare().base.isLayered)
    assertEquals(3, host.recipes.size, "it was not tried again for another version of Lib")

    host.buildProblem = { null }
    assertTrue(prepare(snapshots()).base.isLayered)
  }

  @Test
  fun `what else goes wrong with a bottom layer goes wrong with any server`() {
    host.buildProblem = { Problem("boot_failed", "exited 1") }
    assertThrows(PropelApiException::class.java) { prepare() }
    usePerms(1)
    host.buildProblem = { Problem("download_failed", "no Paper") }
    assertThrows(PropelApiException::class.java) { prepare() }
    assertEquals(2, host.recipes.size)
  }

  @Test
  fun `a file that comes late is missed before any server is asked for it`() {
    val file = "[[files]]\nsrc = \"dev/a.yml\"\ndest = \"plugins/%s/a.yml\"\n"
    for (plugin in listOf(metadata.pluginName, "Carts")) {
      write("propel.toml", PLUGINS + file.format(plugin))
      val problem = assertThrows(LocalInputException::class.java) { prepare() }
      assertEquals("files.src: \"dev/a.yml\" does not exist", problem.message)
    }
    val local = PLUGINS.replace("modrinth:carts@1", "libs/Carts.jar")
    val outside = File(cacheDir.toFile(), "Carts.jar")
    writeJar(outside, "plugin.yml" to "name: Carts")
    Files.createSymbolicLink(project.toPath().resolve("libs/Carts.jar"), outside.toPath())
    write("propel.toml", local)
    val problem = assertThrows(LocalInputException::class.java) { prepare() }
    assertTrue("leads out of the project" in problem.message!!, problem.message)
    assertTrue(host.servers.isEmpty())
  }

  // ── In layers, once that takes one server ───────────────────────────

  /** Has the server built as a whole, and then layer 0 made if it [isWarmed]. */
  private fun prepareCold(isWarmed: Boolean): BaseSnapshots {
    val onWarm = snapshots(LayerPolicy.ON_WARM)
    val cold = prepare(onWarm)
    assertTrue(cold.base.notLayered!!.startsWith("the server that all projects share"))
    val order = checkNotNull(cold.base.toWarm)
    if (isWarmed) assertEquals("snp_2", onWarm.warm(client, order).snapshot.id)
    return onWarm
  }

  /** That it is the first one again, for which nothing was built and no server started. */
  private fun assertStillWhole(snapshots: BaseSnapshots): BaseSnapshot {
    val builds = host.recipes.size
    val prepared = prepare(snapshots)
    assertWhole(null, prepared)
    assertEquals("snp_1", prepared.base.snapshot.id)
    assertTrue(prepared.base.snapshot.cached)
    assertTrue(prepared.base.isRemembered, "so that it is made again if it is not there")
    assertEquals(builds, host.recipes.size)
    assertTrue(host.servers.isEmpty())
    return prepared.base
  }

  private fun assertUpperLayerMade(snapshots: BaseSnapshots, builds: Int = 2) {
    val prepared = prepare(snapshots)
    assertTrue(prepared.base.isLayered)
    assertNotNull(prepared.successor)
    assertNull(prepared.base.toWarm)
    assertEquals(builds, host.recipes.size)
  }

  @Test
  fun `what was built as a whole serves while nothing changes, also on a layer 0 that is there`() {
    prepareCold(isWarmed = true)
    val next = snapshots(LayerPolicy.ON_WARM)
    host.forgetCalls()
    assertNull(assertStillWhole(next).toWarm)
    val upper = remembered(next)!!.idOrName
    assertEquals(
        listOf(upper, "snp_1", "snp_2").map { "GET /v1/snapshots/$it" },
        host.calls.filter { "/snapshots" in it },
    )
    assertEquals(
        listOf(upper, "snp_1"),
        next.remembered(recipe(), metadata, dynamic).map { it.idOrName }.toList(),
    )
  }

  @Test
  fun `layer 0 is still to be made if it is not there, or not any more`() {
    val cold = prepareCold(isWarmed = false)
    val order = checkNotNull(assertStillWhole(snapshots(LayerPolicy.ON_WARM)).toWarm)
    cold.warm(client, order)
    assertNull(assertStillWhole(cold).toWarm)
    host.expire("snp_2")
    assertEquals(order.digest, assertStillWhole(cold).toWarm?.digest)
  }

  @Test
  fun `the first change of what is in it has layer 1 made`() {
    val onWarm = prepareCold(isWarmed = true)
    writeJar(File(project, "libs/Lib.jar"), "plugin.yml" to "name: Lib\nload: STARTUP\nversion: 2")
    assertUpperLayerMade(onWarm)
  }

  @Test
  fun `so has one of a plugin that waits, and from then on layer 1 comes first`() {
    val onWarm = prepareCold(isWarmed = true)
    host.published["modrinth:carts@2"] =
        "Carts.jar" to jarBytes("plugin.yml" to "name: Carts\nversion: 2")
    write("propel.toml", PLUGINS.replace("carts@1", "carts@2"))
    assertUpperLayerMade(onWarm)

    write("propel.toml", PLUGINS) // For which there are both now.
    host.forgetCalls()
    val again = prepare(snapshots(LayerPolicy.ON_WARM))
    assertEquals("snp_3", again.base.snapshot.id)
    assertTrue(again.base.isLayered)
    assertNull(again.successor)
    assertFalse("GET /v1/snapshots/snp_1" in host.calls)
  }

  @Test
  fun `and so has the end of it`() {
    val onWarm = prepareCold(isWarmed = true)
    host.expire("snp_1")
    assertUpperLayerMade(onWarm)
  }

  @Test
  fun `or one that Propel called usable and did not restore`() {
    val onWarm = prepareCold(isWarmed = true)
    onWarm.markUnusable(assertStillWhole(onWarm))
    assertUpperLayerMade(onWarm)
  }

  @Test
  fun `without layer 0, the first server of a session is built as a whole again`() {
    val onWarm = prepareCold(isWarmed = false)
    writeJar(File(project, "libs/Lib.jar"), "plugin.yml" to "name: Lib\nload: STARTUP\nversion: 2")
    val next = prepare(onWarm).base
    assertEquals("snp_2", next.snapshot.id)
    assertFalse(next.isLayered)
    assertNotNull(next.toWarm)
  }

  @Test
  fun `but for a change in a session both layers are made`() {
    val onWarm = prepareCold(isWarmed = false)
    val layerZero = prepare(onWarm).base.toWarm!!.digest
    asked.clear()
    prepare(onWarm, builder(isForChange = true))
    assertEquals(emptyList<String>(), asked, "nothing has changed")
    writeJar(File(project, "libs/Lib.jar"), "plugin.yml" to "name: Lib\nload: STARTUP\nversion: 2")
    val next = prepare(onWarm, builder(isForChange = true)).base
    assertEquals("snp_3", next.snapshot.id)
    assertTrue(next.isLayered)
    assertNull(next.notLayered)
    assertEquals(listOf<String?>(layerZero), asked)
  }

  @Test
  fun `whoever is at work in the background is to end for a server that is built as a whole`() {
    prepare(snapshots(LayerPolicy.NEVER), builder(isForChange = true))
    assertEquals(listOf<String?>(null), asked)
  }

  @Test
  fun `it also serves when layer 1 is gone`() {
    val onWarm = prepareCold(isWarmed = true)
    val both = prepare(snapshots(LayerPolicy.ALWAYS))
    assertEquals("snp_3", both.base.snapshot.id)
    host.servers.forEach { it.end() }
    assertEquals("snp_3", prepare(onWarm).base.snapshot.id)
    host.expire("snp_3")
    val again = prepare(onWarm)
    assertWhole(null, again)
    assertEquals("snp_1", again.base.snapshot.id)
    assertNull(again.base.toWarm)
  }

  @Test
  fun `layer 1 serves without the layer 0 that it was made on`() {
    val onWarm = prepareCold(isWarmed = true)
    prepare(snapshots(LayerPolicy.ALWAYS))
    host.expire("snp_2")
    val base = prepare(onWarm).base
    assertEquals("snp_3", base.snapshot.id)
    assertNull(base.toWarm)
  }

  @Test
  fun `what was built because layer 1 failed serves as well, until something changes`() {
    val onWarm = prepareCold(isWarmed = true)
    val lib = "name: Lib\nload: STARTUP\nversion: "
    writeJar(File(project, "libs/Lib.jar"), "plugin.yml" to "${lib}2")
    host.behavior = Behavior(diesOn = "installPlugins")
    assertWhole("the server stopped as it loaded the plugins", prepare(onWarm))
    host.behavior = Behavior()

    val next = snapshots(LayerPolicy.ON_WARM)
    val again = prepare(next)
    assertWhole(null, again)
    assertEquals("snp_3", again.base.snapshot.id)
    writeJar(File(project, "libs/Lib.jar"), "plugin.yml" to "${lib}3")
    assertUpperLayerMade(next, builds = 3)
  }

  @Test
  fun `a server that could not be built as a whole is made in layers all the same`() {
    write("propel.toml", SERVER)
    prepare(snapshots(LayerPolicy.ON_WARM)) // Layer 0, as it would be for any other project.
    File(project, "empty").mkdirs()
    write("propel.toml", PLUGINS.replace("\"libs/Lib.jar\"", "\"libs/Lib.jar\", \"empty\""))
    val refusal =
        assertThrows(LocalInputException::class.java) { prepare(snapshots(LayerPolicy.NEVER)) }
    assertEquals("plugins: \"empty\" contains no .jar files", refusal.message)

    val onWarm = snapshots(LayerPolicy.ON_WARM)
    assertEquals(1, onWarm.remembered(recipe(), metadata, dynamic).count())
    assertUpperLayerMade(onWarm, builds = 1)
  }

  @Test
  fun `who wants both layers at once does not take what was built as a whole`() {
    prepareCold(isWarmed = true)
    val both = snapshots(LayerPolicy.ALWAYS)
    assertEquals(1, both.remembered(recipe(), metadata, dynamic).count())
    assertUpperLayerMade(both)
  }

  @Test
  fun `nor does a project whose snapshot is layer 0 itself`() {
    write("propel.toml", SERVER)
    prepare(snapshots(LayerPolicy.NEVER))
    val onWarm = snapshots(LayerPolicy.ON_WARM)
    assertNull(remembered(onWarm))
    val prepared = prepare(onWarm)
    assertTrue(prepared.base.isLayered)
    assertEquals("snp_2", prepared.base.snapshot.id)
  }

  // ── As a whole ──────────────────────────────────────────────────────

  @Test
  fun `nobody asks why when the user wanted it so`() {
    val whole = snapshots(LayerPolicy.NEVER)
    assertWhole(null, prepare(whole))
    assertEquals("snp_1", remembered(whole)!!.idOrName)
    assertNull(remembered(whole)!!.waiting)
    assertTrue("waiting/Carts.jar" in host.recipes.single())
  }

  @Test
  fun `what failed is said once and not tried again`() {
    host.behavior = Behavior(installProblem = "'Lib' did not enable")
    assertWhole("'Lib' did not enable", prepare())
    val servers = host.servers.size
    assertWhole(null, prepare())
    assertEquals(servers, host.servers.size)
    assertEquals("snp_2", remembered()!!.idOrName, "nor is the next one expected in layers")
  }

  @Test
  fun `plugins that refuse are not asked again by the next session, unless it is to`() {
    host.behavior = Behavior(installProblem = "'Lib' did not enable")
    assertWhole("'Lib' did not enable", prepare())
    host.behavior = Behavior()

    val servers = host.servers.size
    val next = snapshots()
    assertEquals("snp_2", remembered(next)!!.idOrName, "which an early server starts from")
    assertWhole("'Lib' did not enable", prepare(next))
    assertEquals(servers, host.servers.size)

    assertTrue(prepare(snapshots(cache = DevCache(cacheDir).withoutSnapshots())).base.isLayered)
  }

  @Test
  fun `what else went wrong may not the next time`() {
    host.behavior = Behavior(diesOn = "installPlugins")
    assertWhole("the server stopped as it loaded the plugins", prepare())
    host.behavior = Behavior()
    assertTrue(prepare(snapshots()).base.isLayered)
  }

  @Test
  fun `a Propel that goes meanwhile says nothing about the plugins`() {
    host.behavior = Behavior(ignores = "installPlugins")
    val ended = thread {
      while (host.events.none { it.startsWith("install") }) Thread.sleep(5)
      host.close()
    }
    assertThrows(PropelUnreachableException::class.java) { prepare() }
    ended.join()
  }

  @Test
  fun `a companion that is no use is the reason`() {
    for ((behavior, why) in
        mapOf(
            Behavior(answersHello = false) to "the companion does not answer",
            Behavior(neverReady = true) to "the companion does not answer",
            Behavior(diesOn = "installPlugins") to "the server stopped as it loaded the plugins",
        )) {
      host.behavior = behavior
      assertWhole(why, prepare(snapshots()))
    }
    host.behavior = Behavior(protocolVersion = 1)
    val prepared = prepare(snapshots())
    assertTrue("rotocol" in prepared.base.notLayered!!, prepared.base.notLayered)
    assertEquals(emptyList<String>(), liveServers())
  }

  @Test
  fun `plugins that take forever are, too`() {
    host.behavior = Behavior(ignores = "installPlugins")
    assertWhole("the plugins took too long to load", prepare(builder = builder(installMs = 200)))
  }

  @Test
  fun `a jar that somebody writes as it is sent does not get into the snapshot`() {
    val server =
        ProjectServers(project.toPath(), DevCache(cacheDir))
            .get(client, recipe(), metadata, dynamic)
    val layers =
        RecipeSynthesizer(server.jars, SnapshotTuning()).layers(server.recipe, metadata, dynamic)
            as Layering.Layers
    val lookup = SnapshotLookup()
    val layerZero = LayerZero(project.toPath(), testJars, DevCache(cacheDir), lookup)
    val preparer =
        LayeredSnapshotPreparer(project.toPath(), layerZero, lookup, alwaysMakesBoth = true)
    val work = preparer.Work(layers, lock = null)
    writeJar(File(project, "libs/Lib.jar"), "plugin.yml" to "name: Lib\nversion: 2")

    val problem =
        assertThrows(LayerException::class.java) { preparer.prepare(client, work, builder()) }
    assertEquals("Lib.jar changed while it was sent", problem.reason)
    assertEquals(emptyList<String>(), liveServers())
    assertTrue(host.events.none { it.startsWith("checkpoint") }, host.events.toString())
  }

  // ── Room ────────────────────────────────────────────────────────────

  @Test
  fun `who could make room is asked to`() {
    host.room = 0
    val problem =
        assertThrows(PropelApiException::class.java) { prepare(builder = builder(isBeside = true)) }
    assertEquals(PropelApiException.CAPACITY_EXHAUSTED, problem.code)
    host.room = 1
    host.checkpointProblem = Problem("capacity_exhausted", "no memory for two")
    assertThrows(PropelApiException::class.java) { prepare(builder = builder(isBeside = true)) }
    assertEquals(emptyList<String>(), liveServers(), "it is in nobody's way meanwhile")
  }

  @Test
  fun `where nobody can, the server starts with the plugins, and the next time may do better`() {
    host.checkpointProblem = Problem("capacity_exhausted", "no memory for two")
    assertWhole("there is no room for a server to prepare it in", prepare())
    host.checkpointProblem = null
    assertTrue(prepare().base.isLayered)
  }

  @Test
  fun `what is wrong with Propel itself is said`() {
    host.close()
    assertThrows(IOException::class.java) { prepare() }
  }

  // ── What each server gets ───────────────────────────────────────────

  @Test
  fun `the jars from elsewhere may go from the cache, and those of the project are its own`() {
    val base = prepare().base
    assertTrue(snapshots.isComplete(base))
    Files.writeString(base.toInstall.single().jar.file, "broken")
    assertFalse(snapshots.isComplete(base))
    val local = PLUGINS.replace("modrinth:carts@1", "libs/Carts.jar")
    writeJar(File(project, "libs/Carts.jar"), "plugin.yml" to "name: Carts")
    write("propel.toml", local)
    assertTrue(snapshots.isComplete(prepare().base))
  }

  private companion object {
    const val SERVER = "[server]\ntype = \"paper@26.3\"\neula = true\n"
    const val PLUGINS = "plugins = [\"libs/Lib.jar\", \"modrinth:carts@1\"]\n$SERVER"
  }
}
