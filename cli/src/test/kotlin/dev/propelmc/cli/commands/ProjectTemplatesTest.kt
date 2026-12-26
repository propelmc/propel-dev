package dev.propelmc.cli.commands

import dev.propelmc.cli.Versions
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
      ci: Boolean = true,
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
          ci = ci,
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
            ".github/workflows/test.yml",
            ".gitignore",
            "AGENTS.md",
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

  // ── What tries it on a real server ──────────────────────────────────

  @Test
  fun `the workflow builds it, installs Propel and asks the plugin`() {
    val yaml = Yaml().load<Map<Any, Any>>(ProjectTexts.workflow(spec()))
    val steps = part(part(part(yaml, "jobs"), "test"), "steps", List::class.java)
    val runs = steps.map { (it as Map<*, *>)["run"] ?: it["uses"] }
    assertEquals(
        listOf(
            "actions/checkout@v5",
            "actions/setup-java@v5",
            "sh gradlew build",
            "propelmc/propel@${Versions.PROPEL_ACTION}",
            "propel run --exec \"shop\" --expect \"is running\"",
        ),
        runs,
    )
  }

  @Test
  fun `it runs once for a pull request, also one from the same repository`() {
    // To YAML 1.1, the word is a yes. GitHub reads it as a word.
    val on = part(Yaml().load<Map<Any, Any>>(ProjectTexts.workflow(spec())), true)
    assertEquals(mapOf("branches" to listOf("main", "master")), on["push"])
    assertEquals(setOf("push", "pull_request"), on.keys)
  }

  @Test
  fun `each of the texts says that no server starts without the EULA`() {
    val texts = listOf(ProjectTexts::readme, ProjectTexts::workflow, ProjectTexts::agents)
    for (text in texts.map { it(spec()) }) assertTrue("eula = true" in text, text)
    assertTrue("Never accept it yourself" in ProjectTexts.agents(spec()))
  }

  @Test
  fun `a name that is a command of the server's own is none for the plugin`() {
    for (name in ServerCommands.ALL) {
      val spec = spec().copy(name = name)
      val command = "$name-plugin"
      assertEquals(setOf(command), commandsOf(spec))
      assertTrue("// /$command," in ProjectTemplates.mainClass(spec))
      for (text in listOf(ProjectTexts::readme, ProjectTexts::workflow, ProjectTexts::agents)) {
        assertTrue("--exec \"$command\"" in text(spec), text(spec))
      }
      assertTrue("propel dev exec \"$command\"" in ProjectTexts.agents(spec))
    }
    assertFalse("shop" in ServerCommands.ALL)
  }

  @Test
  fun `a name that is no text in YAML is one all the same`() {
    val words = "true false yes no on off null".split(' ')
    assertTrue(words.none { Yaml().load<Any?>(it) is String }, "without the quotes")
    for (word in words) {
      val spec = spec().copy(name = word, className = word.replaceFirstChar(Char::uppercase))
      assertEquals(setOf(word), commandsOf(spec))
      assertEquals(spec.className, descriptor(spec)["name"])
    }
  }

  private fun descriptor(spec: ProjectSpec): Map<String, Any?> =
      Yaml().load(ProjectTemplates.pluginYml(spec).replace("\${version}", "1.0.0"))

  private fun commandsOf(spec: ProjectSpec) = part(descriptor(spec), "commands").keys

  private fun part(of: Map<*, *>, name: Any) = part(of, name, Map::class.java)

  private fun <T> part(of: Map<*, *>, name: Any, type: Class<T>): T = type.cast(of[name])

  @Test
  fun `it has the Java that the server needs`() {
    for ((paper, java) in listOf("26.3" to 25, "1.21.11" to 21, "1.20.4" to 17)) {
      val workflow = ProjectTexts.workflow(spec(paperVersion = paper))
      assertTrue("java-version: $java\n" in workflow, workflow)
    }
  }

  @Test
  fun `the plugin has the command that they send, and gives the answer that they look for`() {
    assertEquals(setOf("shop"), commandsOf(spec()))
    for (kotlin in listOf(false, true)) {
      val main = ProjectTemplates.mainClass(spec(kotlin, displayName = "The Shop"))
      assertTrue("sender.sendMessage(\"The Shop is running.\")" in main, main)
    }
    val check = "--exec \"shop\" --expect \"is running\""
    for (text in listOf(ProjectTexts.readme(spec()), ProjectTexts.agents(spec()))) {
      assertTrue("propel run $check" in text, text)
    }
    assertTrue("propel dev exec \"shop\" --expect \"is running\"" in ProjectTexts.agents(spec()))
  }

  @Test
  fun `coding agents are told how to have a session of their own, and to end it`() {
    val text = ProjectTexts.agents(spec())
    for (command in listOf("status --timeout", "--detach", "stop", "reload", "logs")) {
      assertTrue("propel dev $command" in text, command)
    }
    assertTrue("`--fresh-world` it **deletes the dev world**" in text, text)
    assertTrue("`propel dev stop` only if one of your calls has" in text, text)
  }

  @Test
  fun `whoever wants neither the workflow nor AGENTS_md gets neither`() {
    ProjectScaffolder().scaffold(spec(ci = false))
    assertTrue(created().none { "AGENTS" in it || ".github" in it }, "${created()}")
    assertTrue("README.md" in created())
  }

  @Test
  fun `coding agents are told where the code is`() {
    assertTrue("`src/main/java`" in ProjectTexts.agents(spec()))
    assertTrue("`src/main/kotlin`" in ProjectTexts.agents(spec(kotlin = true)))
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
