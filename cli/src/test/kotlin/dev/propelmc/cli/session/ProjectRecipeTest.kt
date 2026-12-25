package dev.propelmc.cli.session

import dev.propelmc.cli.config.PropelTomlException
import dev.propelmc.cli.config.PropelTomlReader
import dev.propelmc.cli.testing.shopMetadata
import dev.propelmc.cli.testing.writeJar
import dev.propelmc.cli.watch.FileWatcher
import java.io.File
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class ProjectRecipeTest {

  @TempDir lateinit var temp: File
  private val project by lazy { temp.canonicalFile }

  private val metadata = shopMetadata().copy(paperVersion = "1.21")

  private fun write(path: String, text: String) =
      File(project, path).apply {
        parentFile.mkdirs()
        writeText(text)
      }

  private fun recipe() = ProjectRecipe(project, PropelTomlReader.readProject(project))

  private fun pathOf(path: String) = FileWatcher.pathOf(File(project, path))

  private fun problemsOf(recipe: ProjectRecipe) =
      assertThrows(PropelTomlException::class.java, recipe::reload).problems.single()

  // ── The EULA ────────────────────────────────────────────────────────

  @Test
  fun `the EULA counts as accepted once somebody has said so, and only then`() {
    assertFalse(EulaRecord.isAccepted(project))
    write(".propel/eula", "something else")
    assertFalse(EulaRecord.isAccepted(project))

    EulaRecord.accept(project)
    assertTrue(EulaRecord.isAccepted(project))
  }

  // ── Reading it again ────────────────────────────────────────────────

  @Test
  fun `a reload that fails keeps the recipe as it was`() {
    write("propel.toml", RECIPE)
    val recipe = recipe()
    val before = recipe.declared

    write("propel.toml", RECIPE.replace("true", "false"))
    assertTrue("EULA" in problemsOf(recipe))
    File(project, "propel.toml").delete()
    assertTrue("the file is gone" in problemsOf(recipe))

    assertEquals(before, recipe.declared)
  }

  @Test
  fun `a recipe that goes leaves the default one, for those who accepted the EULA besides`() {
    write("propel.toml", RECIPE)
    val recipe = recipe()
    File(project, "propel.toml").delete()
    EulaRecord.accept(project)

    recipe.reload()

    assertEquals(null, recipe.declared)
    assertEquals("paper@1.21", recipe.effective(metadata).server.type)
  }

  @Test
  fun `the default recipe is for the Paper API that the project compiles against`() {
    write("build.gradle.kts", "compileOnly(\"io.papermc.paper:paper-api:1.21.4-R0.1-SNAPSHOT\")")
    assertEquals("paper@1.21", recipe().effective(metadata).server.type, "the build knows")
    val silent = metadata.copy(paperVersion = "")
    assertEquals("paper@1.21.4", recipe().effective(silent).server.type)
    assertFalse(recipe().isGuess(silent))
  }

  @Test
  fun `and for a current one when nothing says which`() {
    val type = recipe().effective(metadata.copy(paperVersion = "")).server.type
    assertTrue(type.matches(Regex("paper@\\d.*")), type)
    assertTrue(recipe().isGuess(metadata.copy(paperVersion = "")))
  }

  @Test
  fun `it is to be read again until that has worked`() {
    write("propel.toml", RECIPE)
    val recipe = recipe()
    assertTrue(recipe.mustReload, "nobody has watched it since it was read")
    recipe.reload()
    assertFalse(recipe.mustReload)

    write("propel.toml", "nothing")
    repeat(2) {
      problemsOf(recipe)
      assertTrue(recipe.mustReload)
    }
    write("propel.toml", RECIPE)
    recipe.reload()
    assertFalse(recipe.mustReload)
  }

  @Test
  fun `a save right after it was read is a change`() {
    val file = write("propel.toml", RECIPE)
    var hasRead: () -> Unit = {}
    val recipe =
        ProjectRecipe(project, null) { dir -> PropelTomlReader.readProject(dir).also { hasRead() } }
    recipe.reload()
    assertFalse(recipe.changes(pathOf("propel.toml")))

    hasRead = { file.appendText("# saved meanwhile") }
    recipe.reload()
    assertTrue(recipe.changes(pathOf("propel.toml")))
  }

  // ── What concerns it ────────────────────────────────────────────────

  @Test
  fun `a file that the server is made from concerns it once it differs`() {
    write("server/config.yml", "a: 1")
    write("propel.toml", RECIPE + FILES)
    val recipe = recipe()
    val path = pathOf("server/config.yml")

    assertFalse(recipe.changes(path), "it was touched, and nothing more")
    write("server/config.yml", "a: 1, b: 2")
    assertTrue(recipe.changes(path))
    recipe.reload()
    assertFalse(recipe.changes(path))

    File(project, "server/config.yml").delete()
    assertTrue(recipe.changes(path))
  }

  private fun ProjectRecipe.changes(path: String) = sort(listOf(path)).changesServer

  @Test
  fun `what is not the server's is the plugin's`() {
    write("propel.toml", RECIPE)
    val source = pathOf("src/main/java/Shop.java")
    val sorted = recipe().sort(listOf(source, pathOf("propel.toml")))
    assertEquals(listOf(source), sorted.ofPlugin)
    assertFalse(sorted.changesServer)
  }

  @Test
  fun `a library that is written again as it was is nobody's change`() {
    write("propel.toml", RECIPE)
    val recipe = recipe()
    val path = pathOf("libs/api.jar")
    val changes = { recipe.sort(listOf(path)).news.isNotEmpty() }
    write("libs/api.jar", "one")
    assertTrue(changes(), "nobody knows what was there before")
    write("libs/api.jar", "one").setLastModified(1)
    assertFalse(changes())
    write("libs/api.jar", "two")
    assertTrue(changes())
    File(project, "libs/api.jar").delete()
    assertTrue(changes())
    write("libs/api.jar", "two")
    assertTrue(changes())
  }

  @Test
  fun `the jar that the session itself builds is nobody's change`() {
    write("build/libs/shop-1.0.jar", "a jar")
    write("propel.toml", "plugins = [\"build/libs/shop-1.0.jar\"]\n$RECIPE")
    val recipe = recipe()
    recipe.built(metadata)

    for (change in
        listOf<() -> Unit>(
            { write("build/libs/shop-1.0.jar", "another jar") },
            { File(project, "build/libs/shop-1.0.jar").delete() },
        )) {
      change()
      val sorted = recipe.sort(listOf(pathOf("build/libs/shop-1.0.jar")))
      assertFalse(sorted.changesServer)
      assertEquals(emptyList<String>(), sorted.ofPlugin)
    }
  }

  /** A jar with no more in it than its name. */
  private fun writePlugin(path: String, name: String) {
    writeJar(File(project, path), "plugin.yml" to "name: $name\n")
  }

  @Test
  fun `a directory of plugins concerns it with each jar that comes and goes, but for its own`() {
    writePlugin("plugins/vault.jar", "Vault")
    writePlugin("plugins/shop-0.9.jar", "Shop")
    write("propel.toml", "plugins = [\"plugins\"]\n$RECIPE")
    val recipe = recipe()
    recipe.built(metadata)

    File(project, "plugins/shop-0.9.jar").delete()
    assertFalse(recipe.changes(pathOf("plugins/shop-0.9.jar")))
    writePlugin("plugins/shop-1.0.jar", "Shop")
    assertFalse(recipe.changes(pathOf("plugins/shop-1.0.jar")))
    File(project, "plugins/shop-1.0.jar").delete()
    assertEquals(emptyList<String>(), recipe.sort(listOf(pathOf("plugins/shop-1.0.jar"))).ofPlugin)

    writePlugin("plugins/economy.jar", "Economy")
    assertTrue(recipe.changes(pathOf("plugins/economy.jar")))
    File(project, "plugins/vault.jar").delete()
    assertTrue(recipe.changes(pathOf("plugins/vault.jar")))
    recipe.reload()
    assertFalse(recipe.changes(pathOf("plugins/economy.jar")))
  }

  // ── What a build makes of it ────────────────────────────────────────

  /** What the last build has come to for the server. */
  private fun ProjectRecipe.made() = built(metadata).forServer

  @Test
  fun `what a build has made is told once more until it is taken, and is no news after that`() {
    val jar = "build/plugins/boats.jar"
    write("propel.toml", "plugins = [\"$jar\", \"build/libs/shop-1.0.jar\"]\n$RECIPE")
    val recipe = recipe()
    assertEquals(emptySet<String>(), recipe.made())

    write("build/libs/shop-1.0.jar", "the project's own")
    writePlugin(jar, "Boats")
    write("propel.toml", File(project, "propel.toml").readText() + "# saved meanwhile")
    assertEquals(setOf(pathOf(jar)), recipe.built(null).forServer, "of a build that failed too")
    assertFalse(recipe.changes(pathOf(jar)))
    assertTrue(recipe.changes(pathOf("propel.toml")))
    assertEquals(setOf(pathOf(jar)), recipe.made(), "nobody has taken it yet")

    write(jar, "somebody else's")
    assertTrue(recipe.changes(pathOf(jar)), "it is another one by now")
    recipe.reload()
    assertFalse(recipe.changes(pathOf(jar)))
    assertEquals(emptySet<String>(), recipe.made())

    File(project, jar).delete()
    assertEquals(setOf(pathOf(jar)), recipe.made())
    assertFalse(recipe.changes(pathOf(jar)))
  }

  @Test
  fun `a jar that a build renames in a directory of plugins is no news under its old name`() {
    writePlugin("build/plugins/boats-1.jar", "Boats")
    write("propel.toml", "plugins = [\"build/plugins\"]\n$RECIPE")
    val recipe = recipe()
    val (before, after) = pathOf("build/plugins/boats-1.jar") to pathOf("build/plugins/boats-2.jar")

    File(project, "build/plugins/boats-1.jar").delete()
    writePlugin("build/plugins/boats-2.jar", "Boats")
    assertEquals(setOf(before, after), recipe.made())
    for (taken in listOf(false, true)) {
      if (taken) recipe.reload()
      assertEquals(emptySet<String>(), recipe.sort(listOf(before, after)).news, "taken: $taken")
    }

    writePlugin("build/plugins/boats-1.jar", "Boats")
    assertTrue(recipe.changes(before), "somebody has brought it back")
  }

  @Test
  fun `what changes during a build is somebody's save, unless it is in a build directory`() {
    val (library, own) = "libs/economy.jar" to "build/plugins/boats.jar"
    for (jar in listOf(library, own)) writePlugin(jar, "One")
    write("propel.toml", "plugins = [\"$library\", \"$own\"]\n$RECIPE")
    val recipe = recipe()
    assertEquals(emptySet<String>(), recipe.built(metadata).savedMeanwhile)

    for (jar in listOf(library, own)) writePlugin(jar, "Another")
    val built = recipe.built(null)
    assertEquals(setOf(pathOf(library), pathOf(own)), built.forServer)
    assertEquals(setOf(pathOf(library)), built.savedMeanwhile)
    val next = recipe.built(metadata)
    assertEquals(built.forServer, next.forServer)
    assertEquals(emptySet<String>(), next.savedMeanwhile, "that build has seen it")

    File(project, library).delete()
    assertEquals(setOf(pathOf(library)), recipe.built(metadata).savedMeanwhile)
  }

  private companion object {
    const val RECIPE = "[server]\ntype = \"paper@26.3\"\neula = true\n"
    const val FILES = "[[files]]\nsrc = \"server/config.yml\"\ndest = \"plugins/Shop/config.yml\"\n"
  }
}
