package dev.propelmc.gradle

import java.io.File
import org.gradle.testkit.runner.GradleRunner
import org.gradle.testkit.runner.TaskOutcome
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class PropelPluginTest {

  @TempDir lateinit var projectDir: File

  private val baseBuildScript =
      """
      plugins {
          java
          id("dev.propelmc")
      }
      group = "com.example"
      version = "1.0.0"
      repositories {
          mavenCentral()
          maven("https://repo.papermc.io/repository/maven-public/")
      }
      dependencies {
          compileOnly("io.papermc.paper:paper-api:1.21.4-R0.1-SNAPSHOT")
      }
      propel {
          mainClass.set("com.example.TestPlugin")
          pluginName.set("TestPlugin")
      }
      """
          .trimIndent()

  private fun setupProject(buildScript: String) {
    File(projectDir, "settings.gradle.kts").writeText("""rootProject.name = "test-plugin"""")
    File(projectDir, "build.gradle.kts").writeText(buildScript)
  }

  private fun runTask(vararg args: String) =
      GradleRunner.create()
          .withProjectDir(projectDir)
          .withPluginClasspath()
          .withArguments(*args)
          .build()

  @Test
  fun `plugin applies successfully`() {
    setupProject(baseBuildScript)
    val result = runTask("tasks", "--group=propel")
    assertEquals(TaskOutcome.SUCCESS, result.task(":tasks")?.outcome)
    assertTrue(result.output.contains("propelGeneratePluginYml"))
    assertTrue(result.output.contains("propelMetadata"))
  }

  @Test
  fun `propelGeneratePluginYml task runs successfully`() {
    setupProject(baseBuildScript)
    val result = runTask("propelGeneratePluginYml")
    assertEquals(TaskOutcome.SUCCESS, result.task(":propelGeneratePluginYml")?.outcome)
    val pluginYml = File(projectDir, "build/generated/propel/plugin.yml")
    assertTrue(pluginYml.exists(), "plugin.yml should be generated")
  }

  @Test
  fun `processResources includes generated plugin yml`() {
    setupProject(baseBuildScript)
    // Create minimal source so processResources runs fully
    val srcDir = File(projectDir, "src/main/java/com/example")
    srcDir.mkdirs()
    File(srcDir, "TestPlugin.java").writeText("package com.example;\npublic class TestPlugin {}\n")

    val result = runTask("processResources")
    assertEquals(TaskOutcome.SUCCESS, result.task(":processResources")?.outcome)
    val pluginYml = File(projectDir, "build/resources/main/plugin.yml")
    assertTrue(pluginYml.exists(), "plugin.yml should be in processResources output")
    assertTrue(pluginYml.readText().contains("name: TestPlugin"))
  }

  @Test
  fun `a hand-written plugin yml is kept and nothing is generated over it`() {
    setupProject(baseBuildScript)
    val resourcesDir = File(projectDir, "src/main/resources").apply { mkdirs() }
    File(resourcesDir, "plugin.yml").writeText("name: ManualPlugin\n")

    val result = runTask("processResources", "--info")
    assertTrue(result.output.contains("plugin.yml found, skipping"))
    assertNull(result.task(":propelGeneratePluginYml"))
    assertEquals(
        "name: ManualPlugin\n",
        File(projectDir, "build/resources/main/plugin.yml").readText(),
    )
  }

  @Test
  fun `a hand-written paper-plugin yml needs no propel block`() {
    setupProject("plugins {\n  java\n  id(\"dev.propelmc\")\n}")
    val resourcesDir = File(projectDir, "src/main/resources").apply { mkdirs() }
    File(resourcesDir, "paper-plugin.yml").writeText("name: P\nmain: com.example.P\n")

    runTask("processResources")
    assertFalse(File(projectDir, "build/resources/main/plugin.yml").exists())
  }

  @Test
  fun `a project without the Java plugin is told what to apply`() {
    setupProject("plugins { id(\"dev.propelmc\") }")
    val result =
        GradleRunner.create()
            .withProjectDir(projectDir)
            .withPluginClasspath()
            .withArguments("tasks")
            .buildAndFail()
    assertTrue(result.output.contains("Apply the Java or Kotlin JVM plugin"), result.output)
  }

  // ── paperweight-mappings-namespace ──────────────────────────────────
  //
  // The attribute is a claim about the jar's bytecode and it ships in whatever the project
  // publishes, so both the positive and the negative case are load-bearing: stamping a
  // non-paper-api project would make Paper skip a remap the jar actually needs.

  private fun builtManifest(): String {
    val srcDir = File(projectDir, "src/main/java/com/example")
    srcDir.mkdirs()
    File(srcDir, "TestPlugin.java").writeText("package com.example;\npublic class TestPlugin {}\n")
    runTask("jar")
    val jar = File(projectDir, "build/libs/test-plugin-1.0.0.jar")
    assertTrue(jar.exists(), "expected built jar at ${jar.path}")
    return java.util.zip.ZipFile(jar).use { zip ->
      val entry = checkNotNull(zip.getEntry("META-INF/MANIFEST.MF")) { "jar has no manifest" }
      zip.getInputStream(entry).bufferedReader().readText()
    }
  }

  @Test
  fun `stamps mojang mappings namespace on a paper-api project`() {
    setupProject(baseBuildScript)
    assertTrue(
        builtManifest().contains("paperweight-mappings-namespace: mojang"),
        "a paper-api project is Mojang-mapped and must declare it so Paper skips the remap",
    )
  }

  @Test
  fun `detects paper-api declared via the api configuration`() {
    // `api` is a java-library idiom and nothing declares paper-api on compileOnly there. Reading
    // only directly-declared dependencies misses it (compileClasspath extends from api rather
    // than holding it), and the missing stamp costs the project a load-time remap — which the
    // instant lane then reports as baseline drift on every patch.
    setupProject(
        """
        plugins {
            `java-library`
            id("dev.propelmc")
        }
        group = "com.example"
        version = "1.0.0"
        repositories {
            mavenCentral()
            maven("https://repo.papermc.io/repository/maven-public/")
        }
        dependencies {
            api("io.papermc.paper:paper-api:1.21.4-R0.1-SNAPSHOT")
        }
        propel {
            mainClass.set("com.example.TestPlugin")
            pluginName.set("TestPlugin")
        }
        """
            .trimIndent()
    )
    assertTrue(
        builtManifest().contains("paperweight-mappings-namespace: mojang"),
        "paper-api on `api` is still paper-api — the jar is Mojang-mapped and must say so",
    )
  }

  @Test
  fun `does not stamp mappings namespace without a paper-api dependency`() {
    setupProject(
        """
        plugins {
            java
            id("dev.propelmc")
        }
        group = "com.example"
        version = "1.0.0"
        repositories { mavenCentral() }
        propel {
            mainClass.set("com.example.TestPlugin")
            pluginName.set("TestPlugin")
            apiVersion.set("1.21")
        }
        """
            .trimIndent()
    )
    assertFalse(
        builtManifest().contains("paperweight-mappings-namespace"),
        "claiming Mojang mappings on a non-paper-api jar makes Paper skip a remap it needs",
    )
  }

  @Test
  fun `the metadata comes with the jars of sibling projects`() {
    setupProject(baseBuildScript + "\ndependencies { implementation(project(\":lib\")) }\n")
    File(projectDir, "settings.gradle.kts").appendText("\ninclude(\"lib\")\n")
    val lib = File(projectDir, "lib").apply { mkdirs() }
    File(lib, "build.gradle.kts").writeText("plugins { `java-library` }\n")

    val result = runTask("propelMetadataFast")

    assertEquals(TaskOutcome.SUCCESS, result.task(":lib:jar")?.outcome, result.output)
    assertTrue(File(lib, "build/libs/lib.jar").isFile)
  }
}
