package dev.propelmc.cli.session

import dev.propelmc.cli.config.DevWorld
import dev.propelmc.cli.config.FileCopy
import dev.propelmc.cli.config.PropelToml
import dev.propelmc.cli.config.ReloadMode
import dev.propelmc.cli.config.ServerSource
import dev.propelmc.cli.config.ServerSpec
import dev.propelmc.cli.server.LocalInputException
import dev.propelmc.cli.world.SeedWorldTracker.State
import java.io.File
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir

class DevStateTest {

  @TempDir lateinit var project: File
  private val recipe =
      PropelToml(
          ServerSpec("paper", ServerSource.Managed("26.3"), eula = true),
          files = listOf(FileCopy("config.yml", "plugins/Shop/config.yml")),
          world = "seed",
      )

  private fun state(mode: ReloadMode, world: DevWorld = DevWorld("world", null, emptyMap())) =
      DevState(project.toPath(), mode, world, "Shop")

  private fun write(path: String, text: String = path) {
    File(project, path).apply { parentFile.mkdirs() }.writeText(text)
  }

  @Test
  fun `each mode keeps a state of its own`() {
    write("seed/level.dat", "a seed")
    val seeded = DevWorld("world", "seed", emptyMap())

    assertEquals(State.SEEDED, state(ReloadMode.DYNAMIC, seeded).prepare())
    assertEquals(State.KEPT, state(ReloadMode.DYNAMIC, seeded).prepare())
    assertEquals(State.SEEDED, state(ReloadMode.NATIVE, seeded).prepare())

    assertTrue(File(project, ".propel/dev-world/world/level.dat").isFile)
    assertTrue(File(project, ".propel/native/dev-world/world/level.dat").isFile)
    assertEquals(State.SEEDED, state(ReloadMode.NATIVE, seeded).reset())
  }

  @Test
  fun `the same world is one of the same mode, name and seed`() {
    val state = state(ReloadMode.DYNAMIC)
    assertTrue(state.isSameWorldAs(state(ReloadMode.DYNAMIC)))
    assertFalse(state.isSameWorldAs(null))
    assertFalse(state.isSameWorldAs(state(ReloadMode.NATIVE)))
    assertFalse(
        state.isSameWorldAs(state(ReloadMode.DYNAMIC, DevWorld("world", "seed", emptyMap())))
    )
  }

  @Test
  fun `only natively is the state built into the server`() {
    write(".propel/dev-world/world/level.dat")
    assertSame(recipe, state(ReloadMode.DYNAMIC).builtInto(recipe))
  }

  @Test
  fun `without a state, the recipe's own seed stays`() {
    assertEquals(recipe, state(ReloadMode.NATIVE).builtInto(recipe))
  }

  @Test
  fun `the recipe's own files win over what the last server left there`() {
    val kept = ".propel/native"
    write("$kept/dev-world/world/level.dat")
    write("$kept/dev-world/@plugins/Shop/config.yml")
    write("$kept/dev-world/@plugins/Shop/data.yml")
    write("$kept/ops.json", "[]")

    val built = state(ReloadMode.NATIVE).builtInto(recipe)

    assertEquals("$kept/dev-world/world", built.world)
    assertEquals(
        setOf(
            FileCopy("config.yml", "plugins/Shop/config.yml"),
            FileCopy("$kept/dev-world/@plugins/Shop/data.yml", "plugins/Shop/data.yml"),
            FileCopy("$kept/ops.json", "ops.json"),
        ),
        built.files.toSet(),
    )
    assertEquals(3, built.files.size)
  }

  @Test
  fun `what is to start over is left out as if it were gone`() {
    val kept = ".propel/native"
    write("$kept/dev-world/world/level.dat")
    write("$kept/dev-world/@plugins/Shop/data.yml")
    write("$kept/dev-world/@plugins/Trains/data.yml")
    write("$kept/ops.json", "[]")
    write("dev/plugins/Trains/data.yml")
    val trains = ifMissing("plugins/Trains/data.yml")
    val seeded = recipe.copy(files = listOf(trains))
    val ops = FileCopy("$kept/ops.json", "ops.json")
    val shop = FileCopy("$kept/dev-world/@plugins/Shop/data.yml", "plugins/Shop/data.yml")
    val state = state(ReloadMode.NATIVE)

    val withoutData = state.builtInto(seeded, without = StartOver.DEPENDENCIES)
    assertEquals("$kept/dev-world/world", withoutData.world)
    assertEquals(setOf(trains, shop, ops), withoutData.files.toSet())
    val withoutAll = state.builtInto(seeded, without = StartOver.EVERYTHING)
    assertEquals("seed", withoutAll.world)
    assertEquals(setOf(trains, ops), withoutAll.files.toSet())
  }

  private fun ifMissing(dest: String) = FileCopy("dev/$dest", dest, ifMissing = true)

  @Test
  fun `but not where they are only for where there is none`() {
    val own = ".propel/native/dev-world/@plugins/Shop/config.yml"
    write(own)
    write(".propel/native/ops.json", "[]")
    write("dev/plugins/Shop/config.yml")
    write("dev/ops.json")
    val lines = ifMissing("plugins/Shop/lines.yml")
    val server = ifMissing("bukkit.yml")
    val config = FileCopy("dev/plugins/Shop/config.yml", "./plugins/Shop//config.yml", true)
    val seeded = recipe.copy(files = listOf(config, lines, server, ifMissing("ops.json")))

    assertEquals(
        setOf(
            FileCopy(own, "plugins/Shop/config.yml"),
            lines,
            server,
            FileCopy(".propel/native/ops.json", "ops.json"),
        ),
        state(ReloadMode.NATIVE).builtInto(seeded).files.toSet(),
    )
  }

  @Test
  fun `and one of those that is gone is missed although it is not needed`() {
    write(".propel/native/dev-world/@plugins/Shop/config.yml")
    val seeded = recipe.copy(files = listOf(ifMissing("plugins/Shop/config.yml")))
    assertThrows<LocalInputException> { state(ReloadMode.NATIVE).builtInto(seeded) }
  }

  @Test
  fun `what is kept over the recipe's is what goes into the next server`() {
    val shop = ifMissing("plugins/Shop/config.yml")
    val vault = ifMissing("plugins/Vault/config.yml")
    val ops = ifMissing("ops.json")
    // The server's own world, which is not the dev world.
    val pack = ifMissing("world/datapacks/pack.zip")
    for (root in listOf(".propel", ".propel/native")) {
      write("$root/ops.json", "[]")
      write("$root/dev-world/@plugins/Shop/config.yml")
      write("$root/dev-world/@plugins/Vault/config.yml")
      write("$root/dev-world/world/datapacks/pack.zip")
    }
    val files = listOf(shop, vault, ops, pack)
    val dynamic = state(ReloadMode.DYNAMIC)

    assertEquals(
        mapOf(
            shop to ".propel/dev-world/@plugins/Shop/config.yml",
            ops to ".propel/ops.json",
        ),
        dynamic.keptOver(files, emptyList()),
    )
    assertEquals(setOf(shop, vault, ops), dynamic.keptOver(files, listOf("Vault")).keys)
    val native = state(ReloadMode.NATIVE).keptOver(files, emptyList())
    assertEquals(setOf(shop, vault, ops), native.keys)
    assertEquals(".propel/native/ops.json", native[ops])
    assertTrue(dynamic.keptOver(files.map { it.copy(ifMissing = null) }, emptyList()).isEmpty())
  }

  @Test
  fun `natively, the data of every plugin is built in`() {
    val vault = ".propel/native/dev-world/@plugins/Vault/money.yml"
    write(vault)
    assertTrue(
        FileCopy(vault, "plugins/Vault/money.yml") in
            state(ReloadMode.NATIVE).builtInto(recipe).files
    )
  }

  @Test
  fun `natively, so is what else the server's directory had, unless the recipe has it`() {
    val kept = ".propel/native/dev-world/@server"
    write("$kept/bluemap/web/index.html")
    write("$kept/whitelist.json")
    write("$kept/usercache.json")
    val own = FileCopy("dev/whitelist.json", "whitelist.json")
    val files = listOf(own, ifMissing("usercache.json"))
    write("dev/usercache.json")
    val native = state(ReloadMode.NATIVE)

    assertEquals(
        setOf(
            own,
            FileCopy("$kept/bluemap/web/index.html", "bluemap/web/index.html"),
            FileCopy("$kept/usercache.json", "usercache.json"),
        ),
        native.builtInto(recipe.copy(files = files)).files.toSet(),
    )
    assertEquals(setOf("server/whitelist.json"), native.overruled(files))
    val withoutAll = native.builtInto(recipe.copy(files = files), StartOver.EVERYTHING)
    assertEquals(files.toSet(), withoutAll.files.toSet())
  }

  @Test
  fun `the other plugins' data can go without the project's own`() {
    fun kept() = state(ReloadMode.DYNAMIC).store.pluginsWithData()
    for (plugin in listOf("Shop", "Vault", "Perms")) {
      write(".propel/dev-world/@plugins/$plugin/config.yml")
    }

    assertEquals(
        setOf("Vault"),
        state(ReloadMode.DYNAMIC).forgetDependencies(listOf("Vault", "Shop")),
    )
    assertEquals(setOf("Perms", "Shop"), kept())
    // Before a server has said whose it is, it is everybody's but the project's.
    assertEquals(setOf("Perms"), state(ReloadMode.DYNAMIC).forgetDependencies(null))
    assertEquals(setOf("Shop"), kept())
  }

  @Test
  fun `natively all of it goes, as all of it is built in`() {
    for (plugin in listOf("Shop", "Vault", "Former")) {
      write(".propel/native/dev-world/@plugins/$plugin/config.yml")
    }
    val native = state(ReloadMode.NATIVE)
    assertEquals(setOf("Former", "Vault"), native.forgetDependencies(listOf("Vault", "Shop")))
    assertEquals(setOf("Shop"), native.store.pluginsWithData())
  }

  @Test
  fun `and they are the recipe's own however it writes their place`() {
    write(".propel/native/dev-world/@plugins/Shop/config.yml")
    val written = recipe.copy(files = listOf(FileCopy("config.yml", "./plugins//Shop/config.yml")))
    assertEquals(written.files, state(ReloadMode.NATIVE).builtInto(written).files)
  }
}
