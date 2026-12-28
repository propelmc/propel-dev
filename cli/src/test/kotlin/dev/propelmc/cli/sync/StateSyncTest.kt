package dev.propelmc.cli.sync

import dev.propelmc.cli.config.DevWorld
import dev.propelmc.cli.config.FileCopy
import dev.propelmc.cli.ipc.CompanionClient
import dev.propelmc.cli.ipc.TransferResult
import dev.propelmc.cli.testing.FakeCompanionSocket
import dev.propelmc.cli.world.AppliedDelta
import dev.propelmc.cli.world.DevWorldStore
import dev.propelmc.cli.world.SyncScope
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/** What goes over the wire. The whole way is in the companion's `StateTransferLoopbackTest`. */
class StateSyncTest {

  @TempDir lateinit var temp: Path
  private val companion = FakeCompanionSocket()
  private val client = CompanionClient({ companion.endpoint })
  private val scope = SyncScope("dev", "Shop")
  private val sync by lazy { StateSync(DevWorldStore(temp), client, timeoutMs = 5_000) }

  @BeforeEach
  fun setUp() {
    companion.start()
    client.connect(5_000)
    companion.awaitConnection()
  }

  @AfterEach
  fun tearDown() {
    client.close()
    companion.close()
  }

  private fun write(path: String, text: String): Path {
    val file = temp.resolve(path)
    Files.createDirectories(file.parent)
    return Files.writeString(file, text)
  }

  /** A file of the project's with [text] that the recipe copies to [dest]. */
  private fun copied(dest: String, text: String, ifMissing: Boolean? = null) =
      mapOf(FileCopy("dev/$dest", dest, ifMissing) to write("dev/$dest", text))

  private fun requestId() =
      Regex("\"requestId\":\"([^\"]+)\"").find(companion.received[1])!!.groupValues[1]

  private fun <T> answering(work: () -> T, answer: (String) -> Unit, after: Int): T {
    val result = CompletableFuture.supplyAsync(work)
    companion.awaitReceived(after)
    answer(requestId())
    return result.get(5, TimeUnit.SECONDS)
  }

  /** What was pushed, by path. */
  private fun pushed(): Map<String, String> {
    val files = linkedMapOf<String, ByteArrayOutputStream>()
    val target =
        object : BundleReader.Target {
          override fun open(path: String): OutputStream =
              ByteArrayOutputStream().also { files[path] = it }

          override fun deleted(path: String) = error("a push deletes nothing")
        }
    BundleReader(companion.payloads.reduce(ByteArray::plus).inputStream()).read(target)
    return files.mapValues { it.value.toString(Charsets.UTF_8) }
  }

  private val pushOk = { id: String ->
    companion.send("""{"type":"filesPushed","requestId":"$id","status":"ok"}""")
  }

  @Test
  fun `a push takes the state and the build`() {
    write("dev-world/dev/level.dat", "level")
    write("ops.json", "[]")
    val jar = write("build/shop.jar", "jar")

    val result = answering({ sync.push(scope, mapOf("plugin.jar" to jar)) }, pushOk, after = 3)

    assertTrue(result is TransferResult.Ok, "$result")
    assertEquals(
        mapOf("ops.json" to "[]", "world/level.dat" to "level", "build/plugin.jar" to "jar"),
        pushed(),
    )
    assertEquals("/srv/server/.propel-dev/build/plugin.jar", StateSync.guestBuildPath("plugin.jar"))
  }

  @Test
  fun `what the recipe copies takes the place of what the last server left`() {
    write("dev-world/@plugins/Shop/config.yml", "from the last server")
    write("dev-world/@plugins/Shop/data.yml", "data")
    val config = "plugins/Shop/config.yml"
    val ofRecipe = copied(config, "from the project")

    answering({ sync.push(scope, ofRecipe = ofRecipe) }, pushOk, after = 3)

    assertEquals(
        mapOf(config to "from the project", "plugins/Shop/data.yml" to "data"),
        pushed(),
    )
  }

  @Test
  fun `with if_missing, only where the last server left none`() {
    write("dev-world/@plugins/Shop/config.yml", "from the last server")
    val ofRecipe =
        copied("plugins/Shop/config.yml", "from the project", ifMissing = true) +
            copied("plugins/Shop/lines.yml", "from the project", ifMissing = true)

    answering({ sync.push(scope, ofRecipe = ofRecipe) }, pushOk, after = 3)

    assertEquals(
        mapOf(
            "plugins/Shop/config.yml" to "from the last server",
            "plugins/Shop/lines.yml" to "from the project",
        ),
        pushed(),
    )
  }

  @Test
  fun `what the server's directory had beside goes along, but not over the recipe's`() {
    write("dev-world/@server/bluemap/web/index.html", "map")
    write("dev-world/@server/whitelist.json", "[1]")
    write("dev-world/dev/dimensions/minecraft/overworld/region/a.mca", "blocks")
    write("dev-world/dev/dimensions/minecraft/arena/region/a.mca", "arena")

    answering({ sync.push(scope, overruled = setOf("server/whitelist.json")) }, pushOk, after = 3)

    assertEquals(
        mapOf(
            "dimensions/minecraft/arena/region/a.mca" to "arena",
            "server/bluemap/web/index.html" to "map",
            "world/region/a.mca" to "blocks",
        ),
        pushed(),
    )
  }

  @Test
  fun `a push takes the data of the plugins it builds on`() {
    write("dev-world/@plugins/Vault/money.yml", "rich")
    write("dev-world/@plugins/Else/config.yml", "another project's")
    val withVault = SyncScope("dev", "Shop", listOf("Vault"))

    answering({ sync.push(withVault) }, pushOk, after = 3)

    assertEquals(mapOf("plugins/Vault/money.yml" to "rich"), pushed())
  }

  @Test
  fun `what the recipe copies stays with the server as long as the state has nothing there`() {
    write("dev-world/@plugins/Shop/data.yml", "data")
    val config = copied("plugins/Vault/config.yml", "from the project")

    answering({ sync.push(scope, ofRecipe = config) }, pushOk, after = 3)

    // Alone, it would replace all that the plugin made beside it in the snapshot.
    assertEquals(mapOf("plugins/Shop/data.yml" to "data"), pushed())
  }

  @Test
  fun `a plugin whose files the server has not gets all that the recipe copies`() {
    write("dev-world/@plugins/Shop/config.yml", "theirs")
    val files =
        copied("plugins/Shop/config.yml", "declared") +
            copied("plugins/Trains/trains.yml", "a train") +
            copied("plugins/Perms/perms.yml", "is there already")
    val all = scope.copy(dependencies = listOf("Trains", "Perms"))
    val bare = setOf("Shop", "Trains")
    answering({ sync.push(all, ofRecipe = files, bare = bare) }, pushOk, after = 3)
    assertEquals(
        mapOf("plugins/Shop/config.yml" to "declared", "plugins/Trains/trains.yml" to "a train"),
        pushed(),
    )
  }

  @Test
  fun `a pull asks with what is here and applies what comes`() {
    write("dev-world/dev/level.dat", "level")
    val bundle = ByteArrayOutputStream()
    BundleWriter(bundle).apply {
      file("world/level.dat", "played".byteInputStream())
      finish()
    }

    val result =
        answering(
            { sync.pull(scope) },
            { id ->
              companion.send(
                  """{"type":"filesDelta","requestId":"$id","status":"ok","skipped":["a:b"],"lost":["Shops"]}"""
              )
              companion.send(
                  """{"type":"chunk","requestId":"$id","payload":${bundle.size()},"last":true}""",
                  bundle.toByteArray(),
              )
            },
            after = 2,
        )

    assertEquals(
        TransferResult.Ok(StateSync.Pulled(AppliedDelta(1, 0, 6), listOf("a:b"), listOf("Shops"))),
        result,
    )
    assertTrue(companion.received[1].contains("\"world/level.dat\":{\"size\":5,"))
    assertEquals("played", Files.readString(temp.resolve("dev-world/dev/level.dat")))
  }

  @Test
  fun `a pull that fails is passed on`() {
    companion.dropConnection()
    assertSame(TransferResult.ServerExited, sync.pull(scope))
  }

  @Test
  fun `a world is generated only while the project has none`() {
    val world = DevWorld("dev", null, mapOf("level-seed" to 42L, "generate-structures" to false))

    val first = sync.refreshRequest(world)
    assertEquals("dev", first.worldName)
    assertEquals(mapOf("level-seed" to "42", "generate-structures" to "false"), first.generation)

    write("dev-world/dev/level.dat", "level")
    assertNull(sync.refreshRequest(world).generation)
  }
}
