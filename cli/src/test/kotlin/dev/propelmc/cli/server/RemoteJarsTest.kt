package dev.propelmc.cli.server

import dev.propelmc.cli.config.PluginSource
import dev.propelmc.cli.config.PropelToml
import dev.propelmc.cli.config.RemoteJar
import dev.propelmc.cli.config.ServerSource
import dev.propelmc.cli.config.ServerSpec
import dev.propelmc.cli.propel.Features
import dev.propelmc.cli.propel.PropelApiException
import dev.propelmc.cli.propel.PropelUnreachableException
import dev.propelmc.cli.testing.FakePropelHost
import dev.propelmc.cli.testing.FakePropelHost.Problem
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class RemoteJarsTest {

  @TempDir lateinit var home: Path
  private val host = FakePropelHost()
  private val client = host.client()
  private val jars by lazy { RemoteJars(DevCache(home.resolve("cache"))) }

  private val luckperms = PluginSource.Modrinth("luckperms", "5.5.71")
  private val via = PluginSource.Url("https://example.org/Via.jar", "00")
  private val recipe =
      PropelToml(
          ServerSpec("paper", ServerSource.Managed("26.3"), eula = true),
          plugins = listOf(luckperms, PluginSource.Path("libs/a.jar"), via, luckperms),
      )

  init {
    host.published["modrinth:luckperms@5.5.71"] = "LuckPerms.jar" to "lp".toByteArray()
    host.published["https://example.org/Via.jar"] = "Via.jar" to "via".toByteArray()
  }

  @AfterEach
  fun tearDown() {
    client.close()
    host.close()
  }

  private fun get(recipe: PropelToml = this.recipe, lock: String? = null) = contents {
    jars.get(client, recipe, lock)
  }

  /** What a session with `--refresh` goes by. */
  private fun refresh() = RemoteJars(DevCache(home.resolve("cache")).withoutSnapshots())

  private fun remembered(lock: String? = null) = contents { jars.remembered(recipe, lock) }

  private fun contents(get: () -> Map<PluginSource.Remote, RemoteJar>?) =
      get()?.mapValues { (_, jar) -> "${jar.fileName}: ${Files.readString(jar.file)}" }

  private val all = mapOf(luckperms to "LuckPerms.jar: lp", via to "Via.jar: via")

  private fun downloads() = host.calls.count { it.startsWith("GET /v1/blobs/") }

  private fun resolves() = host.calls.count { it == "POST /v1/plugins/resolve" }

  @Test
  fun `gets each jar from Propel once`() {
    assertEquals(all, get())
    assertEquals(1 to 2, resolves() to downloads())
    host.close()
    assertEquals(all, get())
    assertNull(remembered(lock = "another lock may pin another jar"))
  }

  @Test
  fun `one that is damaged comes from Propel again`() {
    get()
    val jar = Files.list(home.resolve("cache/blobs")).use { it.findFirst().get() }
    Files.writeString(jar, "half a j")
    assertEquals(all, get())
    assertEquals(2 to 3, resolves() to downloads())
    assertEquals(all, get())
    assertEquals(2 to 3, resolves() to downloads(), "and is good from then on")
  }

  @Test
  fun `a refresh has Propel look once in a session`() {
    get()
    host.published["modrinth:luckperms@5.5.71"] = "LuckPerms.jar" to "replaced".toByteArray()
    assertEquals(all, get())
    val replaced = all + (luckperms to "LuckPerms.jar: replaced")
    val refreshed = refresh()
    host.resolveProblem = Problem("in_use", "somebody prunes")
    assertThrows(PropelApiException::class.java) { refreshed.get(client, recipe, null) }
    host.resolveProblem = null
    repeat(2) { assertEquals(replaced, contents { refreshed.get(client, recipe, null) }) }
    assertEquals(3, resolves(), "it has not looked before it has an answer")
    assertEquals(replaced, get(), "and nobody goes back to the old one")
  }

  @Test
  fun `a recipe of the project's own jars asks nobody`() {
    val local = recipe.copy(plugins = listOf(PluginSource.Path("libs/a.jar")))
    assertEquals(emptyMap<PluginSource, String>(), get(local))
    assertEquals(emptyMap<PluginSource, String>(), contents { jars.remembered(local, null) })
    assertEquals(emptyList<String>(), host.calls)
  }

  @Test
  fun `knows without Propel what it knew before`() {
    assertNull(remembered())
    get()
    host.forgetCalls()
    assertEquals(all, remembered())
    assertNull(remembered(lock = "another lock may pin another jar"))
    Files.list(home.resolve("cache/blobs")).use { Files.delete(it.findFirst().get()) }
    assertNull(remembered(), "one of them is not here any more")
    assertEquals(emptyList<String>(), host.calls)
  }

  @Test
  fun `a runtime that resolves no plugins is not asked, and leaves them as this machine knows them`() {
    get()
    host.features = FakePropelHost.FIRECRACKER - Features.PLUGINS_RESOLVE
    host.forgetCalls()
    host.client().use { older ->
      assertEquals(all, contents { jars.get(older, recipe, null) })
      assertNull(contents { jars.get(older, recipe, "never asked before") })
    }
    assertEquals(0, resolves())
  }

  @Test
  fun `a plugin that Propel cannot find is for the build to complain about`() {
    host.published.clear()
    assertNull(get())
  }

  @Test
  fun `nor does a name that Propel takes and nobody else could keep the session from starting`() {
    host.published["modrinth:luckperms@5.5.71"] = "Luck: Perms.jar" to "lp".toByteArray()
    assertNull(get())
  }

  @Test
  fun `one that cannot be looked up today is what it was yesterday`() {
    get()
    host.resolveProblem = Problem("download_failed", "Modrinth does not answer")
    val refreshed = refresh()
    repeat(2) { assertEquals(all, contents { refreshed.get(client, recipe, null) }) }
    assertEquals(2, resolves(), "a session waits for Modrinth no second time")
    assertNull(get(lock = "never asked before"))
  }

  @Test
  fun `jars that Propel has removed in between are resolved again, once`() {
    host.missingBlobs = 1
    assertEquals(all, get())
    assertEquals(2, resolves())
    Files.walk(home.resolve("cache")).use { files ->
      files.filter(Files::isRegularFile).forEach(Files::delete)
    }
    host.missingBlobs = 2
    assertNull(get())
    assertEquals(4, resolves())
  }

  @Test
  fun `what is wrong with Propel itself is said`() {
    host.resolveProblem = Problem("in_use", "somebody prunes")
    val e = assertThrows(PropelApiException::class.java) { get() }
    assertEquals("in_use", e.code)
    host.resolveProblem = null
    host.blobProblem = Problem("internal", "its disk is broken")
    val broken = assertThrows(PropelApiException::class.java) { get() }
    assertEquals("internal", broken.code)
    host.close()
    assertThrows(PropelUnreachableException::class.java) { get() }
  }

  @Test
  fun `a jar that nobody asks for any more goes with time`() {
    get()
    val old = home.resolve("cache/blobs/${"0".repeat(64)}.jar")
    Files.writeString(old, "an old version")
    Files.setLastModifiedTime(old, FileTime.fromMillis(0))
    get(lock = "a new one")
    assertFalse(Files.exists(old))
    assertEquals(all, remembered())
  }

  @Test
  fun `who breaks it off gets out of it`() {
    Thread.currentThread().interrupt()
    assertThrows(InterruptedException::class.java) { get() }
  }

  @Test
  fun `a disk that takes no jars leaves them unknown`() {
    Files.writeString(home.resolve("cache"), "a file in its place")
    assertNull(get())
  }
}
