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

  private val metadata = shopMetadata().copy(paperApiVersion = "1.21")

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
    write("build.gradle.kts", "compileOnly(\"io.papermc.paper:paper-api:1.21.11-R0.1-SNAPSHOT\")")
    assertEquals("paper@1.21.11", recipe().effective(metadata).server.type)
  }

  @Test
  fun `and for a current one when nothing says which`() {
    val type = recipe().effective(metadata.copy(paperApiVersion = "")).server.type
    assertTrue(type.matches(Regex("paper@\\d.*")), type)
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
  fun `the jar that the session itself builds is nobody's change`() {
    write("build/libs/shop-1.0.jar", "a jar")
    write("propel.toml", "plugins = [\"build/libs/shop-1.0.jar\"]\n$RECIPE")
    val recipe = recipe()
    recipe.plugin = metadata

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
    recipe.plugin = metadata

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

  @Test
  fun `what a build has made is told once more until it is taken, and is no news after that`() {
    val jar = "build/plugins/boats.jar"
    write("propel.toml", "plugins = [\"$jar\", \"build/libs/shop-1.0.jar\"]\n$RECIPE")
    val recipe = recipe()
    recipe.plugin = metadata
    assertEquals(emptySet<String>(), recipe.remade())

    write("build/libs/shop-1.0.jar", "the project's own")
    writePlugin(jar, "Boats")
    write("propel.toml", File(project, "propel.toml").readText() + "# saved meanwhile")
    assertEquals(setOf(pathOf(jar)), recipe.remade())
    assertFalse(recipe.changes(pathOf(jar)))
    assertTrue(recipe.changes(pathOf("propel.toml")))
    assertEquals(setOf(pathOf(jar)), recipe.remade(), "nobody has taken it yet")

    write(jar, "somebody else's")
    assertTrue(recipe.changes(pathOf(jar)), "it is another one by now")
    recipe.reload()
    assertFalse(recipe.changes(pathOf(jar)))
    assertEquals(emptySet<String>(), recipe.remade())

    File(project, jar).delete()
    assertEquals(setOf(pathOf(jar)), recipe.remade())
    assertFalse(recipe.changes(pathOf(jar)))
  }

  private companion object {
    const val RECIPE = "[server]\ntype = \"paper@26.3\"\neula = true\n"
    const val FILES = "[[files]]\nsrc = \"server/config.yml\"\ndest = \"plugins/Shop/config.yml\"\n"
  }
}
