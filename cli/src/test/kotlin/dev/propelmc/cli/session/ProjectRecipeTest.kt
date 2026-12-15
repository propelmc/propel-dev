package dev.propelmc.cli.session

import dev.propelmc.cli.config.PropelTomlException
import dev.propelmc.cli.config.PropelTomlReader
import dev.propelmc.cli.gradle.ProjectMetadata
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

  private val metadata =
      ProjectMetadata(
          jarPath = "build/libs/shop-1.0.jar",
          paperApiVersion = "1.21",
          mainClass = "com.example.Shop",
          pluginName = "Shop",
          projectDir = ".",
          version = "1.0",
      )

  private fun write(path: String, text: String) =
      File(project, path).apply {
        parentFile.mkdirs()
        writeText(text)
      }

  private fun recipe() = ProjectRecipe(project, PropelTomlReader.readProject(project))

  private fun pathOf(path: String) = ProjectBuild.pathOf(File(project, path))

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

    assertTrue(recipe.isServerFile(path))
    assertFalse(recipe.concerns(listOf(path)), "it was touched, and nothing more")
    write("server/config.yml", "a: 1, b: 2")
    assertTrue(recipe.concerns(listOf(path)))
    recipe.reload()
    assertFalse(recipe.concerns(listOf(path)))

    File(project, "server/config.yml").delete()
    assertTrue(recipe.concerns(listOf(path)))
    assertFalse(recipe.isServerFile(pathOf("src/main/java/Shop.java")))
  }

  @Test
  fun `the jar that the session itself builds never does`() {
    write("build/libs/shop-1.0.jar", "a jar")
    write("propel.toml", "plugins = [\"build/libs/shop-1.0.jar\"]\n$RECIPE")
    val recipe = recipe()
    recipe.plugin = metadata
    val jar = pathOf("build/libs/shop-1.0.jar")

    write("build/libs/shop-1.0.jar", "another jar")

    assertFalse(recipe.concerns(listOf(jar)))
    assertTrue(recipe.isServerFile(jar), "nor is it one of the plugin's sources")
  }

  private companion object {
    const val RECIPE = "[server]\ntype = \"paper@26.3\"\neula = true\n"
    const val FILES = "[[files]]\nsrc = \"server/config.yml\"\ndest = \"plugins/Shop/config.yml\"\n"
  }
}
