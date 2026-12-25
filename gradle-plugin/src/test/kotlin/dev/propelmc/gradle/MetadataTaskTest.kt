package dev.propelmc.gradle

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.File
import java.util.jar.JarOutputStream
import org.gradle.testkit.runner.GradleRunner
import org.gradle.testkit.runner.TaskOutcome
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class MetadataTaskTest {

  @TempDir lateinit var projectDir: File

  private fun setupProject(buildScript: String, createSource: Boolean = true) {
    File(projectDir, "settings.gradle.kts").writeText("""rootProject.name = "test-plugin"""")
    File(projectDir, "build.gradle.kts").writeText(buildScript)
    if (createSource) {
      val srcDir = File(projectDir, "src/main/java/com/example")
      srcDir.mkdirs()
      File(srcDir, "TestPlugin.java")
          .writeText(
              """
              package com.example;
              public class TestPlugin {}
              """
                  .trimIndent()
          )
    }
  }

  private fun runTask(vararg args: String) =
      GradleRunner.create()
          .withProjectDir(projectDir)
          .withPluginClasspath()
          .withArguments(*args)
          .build()

  private fun readMetadata(): JsonObject {
    val json = File(projectDir, "build/propel/metadata.json").readText()
    return JsonParser.parseString(json).asJsonObject
  }

  private val baseBuildScript =
      """
      plugins {
          java
          id("dev.propelmc")
      }
      group = "com.example"
      version = "2.5.0"
      repositories {
          mavenCentral()
          maven("https://repo.papermc.io/repository/maven-public/")
      }
      dependencies {
          compileOnly("io.papermc.paper:paper-api:1.21.4-R0.1-SNAPSHOT")
      }
      propel {
          mainClass.set("com.example.TestPlugin")
          pluginName.set("MyPlugin")
      }
      """
          .trimIndent()

  @Test
  fun `metadata contains expected keys`() {
    setupProject(baseBuildScript)
    val result = runTask("propelMetadata")
    assertEquals(TaskOutcome.SUCCESS, result.task(":propelMetadata")?.outcome)

    val metadata = readMetadata()
    assertTrue(metadata.has("jarPath"), "metadata should contain jarPath")
    assertTrue(metadata.has("mainClass"), "metadata should contain mainClass")
    assertTrue(metadata.has("pluginName"), "metadata should contain pluginName")
    assertTrue(metadata.has("version"), "metadata should contain version")
    assertTrue(metadata.has("paperApiVersion"), "metadata should contain paperApiVersion")
  }

  @Test
  fun `metadata includes correct project version`() {
    setupProject(baseBuildScript)
    runTask("propelMetadata")
    val metadata = readMetadata()

    assertEquals("2.5.0", metadata.get("version").asString)
  }

  @Test
  fun `metadata includes correct field values`() {
    setupProject(baseBuildScript)
    runTask("propelMetadata")
    val metadata = readMetadata()

    assertEquals("com.example.TestPlugin", metadata.get("mainClass").asString)
    assertEquals("MyPlugin", metadata.get("pluginName").asString)
    assertEquals("1.21", metadata.get("paperApiVersion").asString)
  }

  @Test
  fun `metadata includes depend softdepend load and apiVersion fields`() {
    setupProject(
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
            pluginName.set("MyPlugin")
            depend.set(listOf("WorldGuard", "Vault"))
            softDepend.set(listOf("PlaceholderAPI"))
        }
        """
            .trimIndent()
    )
    runTask("propelMetadata")
    val metadata = readMetadata()

    val depend = metadata.getAsJsonArray("depend").map { it.asString }
    assertEquals(listOf("WorldGuard", "Vault"), depend)
    val softdepend = metadata.getAsJsonArray("softdepend").map { it.asString }
    assertEquals(listOf("PlaceholderAPI"), softdepend)
    assertTrue(metadata.has("loadbefore"), "metadata should contain loadbefore")
    assertEquals("POSTWORLD", metadata.get("load").asString)
    assertEquals("1.21", metadata.get("apiVersion").asString)
  }

  @Test
  fun `metadata depend defaults to empty list when not set`() {
    setupProject(baseBuildScript)
    runTask("propelMetadata")
    val metadata = readMetadata()

    assertEquals(0, metadata.getAsJsonArray("depend").size())
    assertEquals(0, metadata.getAsJsonArray("softdepend").size())
  }

  @Test
  fun `pluginName defaults to project name when not explicitly set`() {
    setupProject(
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
        propel {
            mainClass.set("com.example.TestPlugin")
        }
        """
            .trimIndent()
    )
    runTask("propelMetadata")
    val metadata = readMetadata()

    assertEquals("test-plugin", metadata.get("pluginName").asString)
  }

  private fun writeResource(name: String, content: String) {
    File(projectDir, "src/main/resources").mkdirs()
    File(projectDir, "src/main/resources/$name").writeText(content)
  }

  @Test
  fun `locations describe the built project`() {
    setupProject(baseBuildScript)
    runTask("propelMetadata")
    val metadata = readMetadata()

    val jar = metadata.get("jarPath").asString
    assertEquals("build/libs/test-plugin-2.5.0.jar", jar)
    assertTrue(File(projectDir, jar).isFile, "propelMetadata must have built the jar")
    val classesDir = File(metadata.get("classesDir").asString)
    assertTrue(File(classesDir, "com/example/TestPlugin.class").isFile)
    assertEquals(
        listOf(classesDir.path),
        metadata.getAsJsonArray("classesDirs").map { it.asString },
    )
    assertTrue(File(metadata.get("resourcesDir").asString, "plugin.yml").isFile)
    assertEquals(0, metadata.getAsJsonArray("runtimeClasspath").size())
  }

  @Test
  fun `propelMetadataFast compiles but builds no jar`() {
    setupProject(baseBuildScript)
    val result = runTask("propelMetadataFast")

    assertEquals(TaskOutcome.SUCCESS, result.task(":compileJava")?.outcome)
    assertNull(result.task(":jar"), "the fast path exists to skip the jar")
    assertEquals("build/libs/test-plugin-2.5.0.jar", readMetadata().get("jarPath").asString)
  }

  @Test
  fun `a project without sources still gets a classes dir`() {
    setupProject(baseBuildScript, createSource = false)
    runTask("propelMetadataFast")
    val metadata = readMetadata()

    assertEquals(0, metadata.getAsJsonArray("classesDirs").size())
    assertTrue(metadata.get("classesDir").asString.endsWith("classes/java/main"))
  }

  @Test
  fun `a shadowJar task wins over the plain jar`() {
    setupProject(
        baseBuildScript +
            "\ntasks.register<Jar>(\"shadowJar\") { archiveClassifier = \"all\"; " +
            "from(sourceSets.main.get().output) }\n"
    )
    val result = runTask("propelMetadata")

    assertEquals(TaskOutcome.SUCCESS, result.task(":shadowJar")?.outcome)
    assertEquals("build/libs/test-plugin-2.5.0-all.jar", readMetadata().get("jarPath").asString)
  }

  @Test
  fun `both tasks work from the configuration cache`() {
    setupProject(baseBuildScript)
    for (task in listOf("propelMetadata", "propelMetadataFast")) {
      runTask(task, "--configuration-cache")
      File(projectDir, "build/propel/metadata.json").delete()
      val second = runTask(task, "--configuration-cache")
      assertTrue(second.output.contains("Reusing configuration cache"), second.output)
      assertEquals("MyPlugin", readMetadata().get("pluginName").asString)
    }
  }

  // ── What a session watches ──────────────────────────────────────────

  private fun writeEmptyJar(file: File) {
    file.parentFile.mkdirs()
    JarOutputStream(file.outputStream()).close()
  }

  @Test
  fun `the jars that the project has itself are told, and none that Gradle made or fetched`() {
    val elsewhere = File(projectDir, "elsewhere/other.jar")
    setupProject(
        """
        plugins {
            java
            id("dev.propelmc")
        }
        repositories { flatDir { dirs("repo") } }
        dependencies {
            compileOnly(files("libs/api.jar", "libs/missing.jar", "libs/classes"))
            compileOnly(files("build/generated.jar", ".gradle/caches/mapped.jar"))
            compileOnly(files("../../elsewhere/other.jar"))
            implementation(fileTree("libs/shaded"))
            implementation(":economy:1.0")
            implementation(project(":library"))
        }
        """
            .trimIndent()
    )
    writeResource("plugin.yml", "name: Shop\nmain: com.example.TestPlugin\nversion: 1\n")
    val project = File(projectDir, "all")
    for (name in listOf("src", "build.gradle.kts")) {
      File(projectDir, name).copyRecursively(File(project, "plugin/$name"))
    }
    File(project, "settings.gradle.kts").writeText("include(\"plugin\", \"library\")")
    File(project, "library").mkdirs()
    // Not in a `build`, which nothing is taken from anyway.
    File(project, "library/build.gradle.kts")
        .writeText("plugins { `java-library` }\ntasks.jar { destinationDirectory = file(\"out\") }")
    val plugin = File(project, "plugin")
    writeEmptyJar(elsewhere)
    val own = listOf("libs/api.jar", "libs/shaded/Gui.JAR", "repo/economy-1.0.jar")
    for (path in own + "build/generated.jar" + ".gradle/caches/mapped.jar") {
      writeEmptyJar(File(plugin, path))
    }
    File(plugin, "libs/classes").mkdirs()

    val build =
        GradleRunner.create()
            .withProjectDir(project)
            .withPluginClasspath()
            .withArguments("propelMetadataFast", "--configuration-cache")
    val metadata = File(plugin, "build/propel/metadata.json")
    repeat(2) {
      val output = build.build().output
      val json = JsonParser.parseString(metadata.readText()).asJsonObject
      val jars = json.getAsJsonArray("localJars").map { File(it.asString) }
      val expected = own + "libs/missing.jar"
      assertEquals(expected.map { File(plugin, it).canonicalFile }.toSet(), jars.toSet(), output)
      metadata.delete()
    }
  }

  // ── What the CLI needs to pick the native fallback ──────────────────

  @Test
  fun `a plain plugin reports nothing that would force the native fallback`() {
    setupProject(baseBuildScript)
    runTask("propelMetadataFast")
    val metadata = readMetadata()

    assertEquals("POSTWORLD", metadata.get("load").asString)
    assertEquals("", metadata.get("bootstrapper").asString)
    assertEquals(false, metadata.get("paperPlugin").asBoolean)
  }

  @Test
  fun `load set in the propel block reaches plugin yml and the metadata`() {
    setupProject("$baseBuildScript\npropel { load.set(\"STARTUP\") }\n")
    runTask("propelMetadataFast")

    assertEquals("STARTUP", readMetadata().get("load").asString)
    val yml = File(projectDir, "build/resources/main/plugin.yml").readText()
    assertTrue(yml.contains("load: STARTUP"), yml)
  }

  @Test
  fun `a hand-written plugin yml overrides the propel block`() {
    setupProject(baseBuildScript)
    writeResource(
        "plugin.yml",
        """
        name: Hand
        main: com.example.Hand
        version: 1
        load: STARTUP
        depend: [Vault]
        loadbefore: [Essentials]
        provides: [Market]
        """
            .trimIndent(),
    )
    runTask("propelMetadataFast")
    val metadata = readMetadata()

    assertEquals("Hand", metadata.get("pluginName").asString)
    assertEquals("com.example.Hand", metadata.get("mainClass").asString)
    assertEquals("STARTUP", metadata.get("load").asString)
    assertEquals(listOf("Vault"), metadata.getAsJsonArray("depend").map { it.asString })
    assertEquals(listOf("Essentials"), metadata.getAsJsonArray("loadbefore").map { it.asString })
    assertEquals(listOf("Market"), metadata.getAsJsonArray("provides").map { it.asString })
  }

  @Test
  fun `a paper plugin reports its bootstrapper`() {
    setupProject(baseBuildScript)
    writeResource(
        "paper-plugin.yml",
        "name: P\nmain: com.example.P\nbootstrapper: com.example.Boot\napi-version: '1.21'\n",
    )
    runTask("propelMetadataFast")
    val metadata = readMetadata()

    assertEquals(true, metadata.get("paperPlugin").asBoolean)
    assertEquals("com.example.Boot", metadata.get("bootstrapper").asString)
  }
}
