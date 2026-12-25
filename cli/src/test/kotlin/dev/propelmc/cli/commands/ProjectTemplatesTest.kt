package dev.propelmc.cli.commands

import dev.propelmc.cli.config.PropelTomlReader
import dev.propelmc.cli.config.ServerSource
import dev.propelmc.cli.testing.RenderTestBase
import java.io.File
import java.io.IOException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.yaml.snakeyaml.Yaml

/** The files of a new project and how [ProjectScaffolder] puts them in place. */
class ProjectTemplatesTest : RenderTestBase() {

  private fun spec(
      kotlin: Boolean = false,
      paperVersion: String = "1.21.11",
      displayName: String = "Shop",
  ) =
      ProjectSpec(
          dir = file("shop"),
          name = "shop",
          displayName = displayName,
          className = "Shop",
          packageName = "com.acme.shop",
          author = "Alex",
          paper = ServerSource.Managed(paperVersion),
          kotlin = kotlin,
          eula = true,
      )

  private fun created(): Set<String> =
      file("shop")
          .walkTopDown()
          .filter { it.isFile }
          .map { it.relativeTo(file("shop")).invariantSeparatorsPath }
          .toSet()

  @Test
  fun `a Java project is complete`() {
    ProjectScaffolder().scaffold(spec())

    assertEquals(
        setOf(
            ".gitignore",
            "README.md",
            "build.gradle.kts",
            "gradle/wrapper/gradle-wrapper.jar",
            "gradle/wrapper/gradle-wrapper.properties",
            "gradlew",
            "gradlew.bat",
            "propel.toml",
            "settings.gradle.kts",
            "src/main/java/com/acme/shop/Shop.java",
            "src/main/resources/config.yml",
            "src/main/resources/plugin.yml",
            "src/test/java/com/acme/shop/ShopTest.java",
        ),
        created(),
    )
  }

  @Test
  fun `the wrapper is the one this repository builds with`() {
    GradleWrapper.install(file("shop"))

    // Gradle runs a module's tests in its own directory.
    val root = File("..").canonicalFile
    for (path in listOf("gradlew", "gradlew.bat", "gradle/wrapper/gradle-wrapper.jar")) {
      assertTrue(
          File(root, path).readBytes().contentEquals(file("shop/$path").readBytes()),
          "$path differs",
      )
    }
    assertTrue(file("shop/gradlew").canExecute())
  }

  @Test
  fun `a Kotlin project applies Kotlin and bundles its library`() {
    ProjectScaffolder().scaffold(spec(kotlin = true))

    val build = file("shop/build.gradle.kts").readText()
    assertTrue(build.contains("kotlin(\"jvm\")") && build.contains("com.gradleup.shadow"), build)
    assertTrue("src/test/kotlin/com/acme/shop/ShopTest.kt" in created())
  }

  @Test
  fun `each language names its toolchain its own way`() {
    // Built for real, kotlin { toolchain { } } does not compile: only java { } has that block.
    val java = ProjectTemplates.buildGradle(spec(paperVersion = "26.3"))
    assertTrue(java.contains("java { toolchain { languageVersion = JavaLanguageVersion.of(25) } }"))
    val kotlin = ProjectTemplates.buildGradle(spec(kotlin = true))
    assertTrue(kotlin.contains("\nkotlin { jvmToolchain(21) }\n"), kotlin)
  }

  @Test
  fun `a project ignores its local state and nothing that should be committed`() {
    val ignored = ProjectTemplates.GITIGNORE.lines()
    assertTrue(".propel/" in ignored)
    assertFalse(ignored.any { it.startsWith("propel") })
  }

  @Test
  fun `the starter recipe is a valid one that says what was chosen`() {
    val text = StarterRecipe.text(ServerSource.Managed("26.3", 273), eula = false)

    val recipe = PropelTomlReader.read(text, "propel.toml")

    assertEquals(StarterRecipe.recipe(ServerSource.Managed("26.3", 273), eula = false), recipe)
    assertEquals("paper@26.3#273", recipe.server.type)
    assertEquals(false, recipe.server.eula)
    assertFalse("propel.lock" in text, "nobody writes one")
  }

  @Test
  fun `a Paper version without MockBukkit gets no server test`() {
    val spec = spec(paperVersion = "1.19.4")
    assertNull(ProjectTemplates.testClass(spec))
    assertFalse(ProjectTemplates.buildGradle(spec).contains("mockbukkit"))

    ProjectScaffolder().scaffold(spec)
    assertFalse(created().any { it.startsWith("src/test") })
  }

  @Test
  fun `a name is free text, so it is escaped for both languages`() {
    val spec = spec(displayName = "A \"B\" \\ \$C\nD")
    val literal = "\"A \\\"B\\\" \\\\ \\u0024C\\nD enabled!\""
    assertTrue(ProjectTemplates.mainClass(spec).contains(literal), ProjectTemplates.mainClass(spec))
    assertTrue(ProjectTemplates.mainClass(spec.copy(kotlin = true)).contains(literal))
  }

  @Test
  fun `the build needs nothing of Propel's`() {
    ProjectScaffolder().scaffold(spec())
    for (file in
        listOf("build.gradle.kts", "settings.gradle.kts", "src/main/resources/plugin.yml")) {
      assertFalse(file("shop/$file").readText().contains("propel"), file)
    }
  }

  @Test
  fun `the descriptor is one, whatever the author is called`() {
    for (author in listOf("Alex", "A \"B\" \\ \$C\t: [x]")) {
      // What Gradle makes of the file, which it reads as a template: \\ and \$ are escaped.
      val expanded =
          ProjectTemplates.pluginYml(spec().copy(author = author))
              .replace("\${version}", "1.0.0")
              .replace(Regex("""\\(.)""")) { it.groupValues[1] }
      val plugin = Yaml().load<Map<String, Any>>(expanded)
      assertEquals(listOf(author), plugin["authors"], expanded)
      assertEquals("Shop" to "com.acme.shop.Shop", plugin["name"] to plugin["main"])
      assertEquals("1.21" to "1.0.0", plugin["api-version"] to plugin["version"])
    }
  }

  @Test
  fun `the README names commands that exist`() {
    val readme = ProjectTemplates.readme("Shop")
    assertTrue(readme.contains("propel dev") && readme.contains("./gradlew build"), readme)
  }

  // ── Rollback ────────────────────────────────────────────────────────

  @Test
  fun `a failure takes the whole project with it`() {
    val scaffolder =
        ProjectScaffolder(
            installWrapper = {
              assertTrue(File(it, "build.gradle.kts").isFile, "there is something to roll back")
              throw IOException("disk full")
            }
        )

    assertThrows(IOException::class.java) { scaffolder.scaffold(spec()) }

    assertFalse(file("shop").exists())
  }

  @Test
  fun `an existing directory is refused and never rolled back`() {
    write("shop/mine", "x")

    assertThrows(IllegalStateException::class.java) { ProjectScaffolder().scaffold(spec()) }

    assertTrue(file("shop/mine").isFile)
  }
}
