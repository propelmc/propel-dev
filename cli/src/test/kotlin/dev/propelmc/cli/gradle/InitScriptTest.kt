package dev.propelmc.cli.gradle

import com.google.gson.JsonParser
import dev.propelmc.cli.ui.RecordingTerminal
import dev.propelmc.cli.ui.TerminalUI
import java.io.File
import java.util.jar.JarFile
import java.util.jar.JarOutputStream
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/** What real builds that know nothing of Propel say with the init script that Gradle is given. */
@Tag("slow")
class InitScriptTest {

  @TempDir lateinit var temp: File
  private val root by lazy { temp.canonicalFile }
  private val terminal = RecordingTerminal()

  @BeforeEach
  fun setUp() {
    write("settings.gradle.kts", "rootProject.name = \"shop\"")
    write("src/main/java/com/acme/Shop.java", "package com.acme; class Shop {}")
    write("src/main/resources/plugin.yml", "name: Shop\nmain: com.acme.Shop\nversion: 1\n")
  }

  private fun write(path: String, text: String) =
      File(root, path).run {
        parentFile.mkdirs()
        writeText(text.trimIndent())
      }

  private fun writeJar(path: String) {
    File(root, path).parentFile.mkdirs()
    JarOutputStream(File(root, path).outputStream()).close()
  }

  private fun <T> build(dir: String = ".", block: (GradleBridge) -> T): T =
      GradleBridge(File(root, dir).normalize(), TerminalUI(terminal)).use(block)

  private fun MetadataResult.get() = checkNotNull(metadataOrNull) { "$this: ${terminal.writes}" }

  @Test
  fun `says where everything is, and makes the jar only where it is wanted`() {
    write("build.gradle.kts", "plugins { java }\nversion = \"2.5\"")
    val jar = File(root, "build/libs/shop-2.5.jar")

    val fast = build { it.metadataFast() }.get()

    assertEquals("build/libs/shop-2.5.jar" to "2.5", fast.jarPath to fast.version)
    assertTrue(File(fast.classesDirs.single(), "com/acme/Shop.class").isFile)
    assertTrue(File(fast.resourcesDir, "plugin.yml").isFile)
    assertEquals(emptyList<String>(), fast.runtimeClasspath)
    assertFalse(fast.hasReobfJar)
    assertFalse(jar.exists(), "the fast path exists to skip the jar")
    assertEquals(fast, build { it.metadata() }.get())
    assertTrue(jar.isFile)
    // What Propel's other tools go by, as its module contract has it.
    val told =
        JsonParser.parseString(File(root, "build/propel/metadata.json").readText()).asJsonObject
    val said = listOf("jarPath", "pluginName", "version").map { told[it].asString }
    assertEquals(listOf("build/libs/shop-2.5.jar", "Shop", "2.5"), said)
    assertTrue("BUILD SUCCESSFUL" in File(root, ".propel/build.log").readText())
  }

  @Test
  fun `a Groovy build with the libraries in its jar has that one`() {
    write(
        "build.gradle",
        """
        plugins { id 'java' }
        tasks.register('shadowJar', Jar) { archiveClassifier = 'all'; from sourceSets.main.output }
        tasks.register('reobfJar')
        """,
    )
    val metadata = build { it.metadata() }.get()
    assertEquals("build/libs/shop-all.jar", metadata.jarPath)
    assertTrue(metadata.hasReobfJar, "as paperweight has it")
    assertTrue(File(root, "build/libs/shop-all.jar").isFile)
  }

  /** A build whose jar has the libraries of a configuration that is on no classpath of its own. */
  private fun shadowed(more: String = "") {
    write(
        "build.gradle.kts",
        """
        plugins { java; id("com.gradleup.shadow") version "9.4.1" }
        val shade by configurations.creating
        configurations.compileOnly { extendsFrom(shade) }
        dependencies { shade(files("libs/csv.jar")); shade(project(":library")); $more }
        tasks.shadowJar { configurations = listOf(shade) }
        """,
    )
    write("settings.gradle.kts", "rootProject.name = \"shop\"\ninclude(\"library\")")
    write("library/build.gradle.kts", "plugins { `java-library` }")
    writeJar("libs/csv.jar")
  }

  @Test
  fun `what Shadow bundles goes to the server, wherever it has that from`() {
    shadowed()
    val expected = listOf("libs/csv.jar", "library/build/libs/library.jar").map { File(root, it) }
    write("gradle.properties", "org.gradle.configuration-cache=true")
    build { bridge ->
      for (cache in listOf("stored", "used")) {
        val libraries = bridge.metadataFast().get().runtimeClasspath.map(::File)
        assertEquals(expected.toSet(), libraries.toSet(), cache)
        assertTrue(libraries.all { it.isFile }, "$libraries")
      }
    }
  }

  @Test
  fun `a jar that no task has made is no success`() {
    write("build.gradle.kts", "plugins { java }\ntasks.jar { enabled = false }")
    build { bridge ->
      bridge.metadataFast().get()
      val failed = assertInstanceOf(MetadataResult.TaskFailed::class.java, bridge.metadata())
      assertTrue("made no build/libs/shop.jar" in failed.reason.single(), "${failed.reason}")
    }
    assertTrue(terminal.writes.any { "made no build/libs/shop.jar" in it })
  }

  @Test
  fun `a build that fails says nothing of the one before`() {
    write("build.gradle.kts", "plugins { java }")
    build { bridge ->
      bridge.metadataFast().get()
      write("src/main/java/com/acme/Shop.java", "package com.acme; class Shop {")
      for (task in listOf(bridge::metadataFast, bridge::metadata)) {
        val failed = assertInstanceOf(MetadataResult.TaskFailed::class.java, task())
        assertTrue(failed.reason.any { "Shop.java" in it }, "${failed.reason}")
      }
    }
  }

  @Test
  fun `works from the configuration cache, which is right after a change of the sources`() {
    write("gradle.properties", "org.gradle.configuration-cache=true")
    write("build.gradle.kts", "plugins { java }")
    build { bridge ->
      for (task in listOf(bridge::metadata, bridge::metadataFast)) {
        val first = task().get()
        File(root, "build/propel/metadata.json").delete()
        assertEquals(first, task().get())
        val log = File(root, ".propel/build.log").readText()
        assertTrue("Reusing configuration cache" in log, log)
      }
      write("src/main/resources/plugin.yml", "name: Market\nmain: com.acme.Shop\nversion: 1\n")
      assertEquals("Market", bridge.metadataFast().get().pluginName)
    }
  }

  @Test
  fun `a project hangs tasks of its own on these, also where its plugin has them already`() {
    // As Propel's own Gradle plugin did up to 0.2.
    val ofPlugin = "tasks.register(\"propelMetadataFast\") { dependsOn(\"classes\") }"
    for (before in listOf("", ofPlugin)) {
      File(root, "build").deleteRecursively()
      write(
          "build.gradle.kts",
          """
          plugins { java }
          $before
          val mine = tasks.register("mine") { doLast { file("build/mine").writeText("") } }
          tasks.matching { it.name in listOf("propelMetadata", "propelMetadataFast") }.configureEach {
            dependsOn(mine)
          }
          """,
      )
      assertEquals("Shop", build { it.metadataFast() }.get().pluginName, before)
      assertTrue(File(root, "build/mine").isFile, before)
    }
  }

  @Test
  fun `only the project here is described, with the jars of those it needs`() {
    write("settings.gradle.kts", "include(\"plugin\", \"library\"); includeBuild(\"tools\")")
    write("tools/settings.gradle.kts", "")
    val untouched =
        """
        plugins { java }
        gradle.projectsEvaluated { check(tasks.names.none { "propel" in it }) { "not here" } }
        """
    write("tools/build.gradle.kts", untouched)
    write("buildSrc/build.gradle.kts", untouched)
    write("build.gradle.kts", "")
    write("library/build.gradle.kts", "plugins { `java-library` }")
    write(
        "plugin/build.gradle.kts",
        "plugins { java }\ndependencies { implementation(project(\":library\")) }",
    )
    File(root, "src").copyRecursively(File(root, "plugin/src"))

    val metadata = build("plugin") { it.metadataFast() }.get()

    assertEquals(
        listOf(File(root, "library/build/libs/library.jar").path),
        metadata.runtimeClasspath,
    )
    assertTrue(File(metadata.runtimeClasspath.single()).isFile)
    assertEquals(MetadataResult.NoPlugin, build { it.metadataFast() }, "the root makes no classes")
  }

  @Test
  fun `the jars that the project has itself are told, and none that Gradle made or fetched`() {
    write("all/settings.gradle.kts", "include(\"plugin\", \"library\")")
    // Not in a `build`, which nothing is taken from anyway.
    write(
        "all/library/build.gradle.kts",
        "plugins { `java-library` }\ntasks.jar { destinationDirectory = file(\"out\") }",
    )
    write(
        "all/plugin/build.gradle.kts",
        """
        plugins { java }
        repositories { flatDir { dirs("repo") } }
        dependencies {
          compileOnly(files("libs/api.jar", "libs/missing.jar", "libs/classes"))
          compileOnly(files("build/generated.jar", ".gradle/caches/mapped.jar"))
          compileOnly(files("../../elsewhere/other.jar"))
          implementation(fileTree("libs/shaded"))
          implementation(":economy:1.0")
          implementation(project(":library"))
        }
        """,
    )
    File(root, "src").copyRecursively(File(root, "all/plugin/src"))
    val own = listOf("libs/api.jar", "libs/shaded/Gui.JAR", "repo/economy-1.0.jar")
    for (path in own + "build/generated.jar" + ".gradle/caches/mapped.jar") {
      writeJar("all/plugin/$path")
    }
    writeJar("elsewhere/other.jar")
    File(root, "all/plugin/libs/classes").mkdirs()

    val jars = build("all/plugin") { it.metadataFast() }.get().localJars

    val expected = own + "libs/missing.jar"
    assertEquals(expected.map { File(root, "all/plugin/$it").path }.toSet(), jars.toSet())
  }

  @Test
  fun `a library that cannot be found is no reason to stop, unless the compiler needs it`() {
    write(
        "build.gradle.kts",
        """
        plugins { java }
        dependencies { runtimeOnly(files("libs/there.jar")); runtimeOnly("no.such:thing:1") }
        """,
    )
    writeJar("libs/there.jar")
    val there = File(root, "libs/there.jar").path
    val metadata = build { it.metadataFast() }.get()
    assertEquals(listOf(there), metadata.runtimeClasspath)
    assertEquals(listOf("no.such:thing:1"), metadata.missingLibraries)
  }

  // ── The names of Minecraft's classes ──────────────────────────────
  // What the manifest says of them is a claim about the jar. A wrong one makes Paper skip a
  // translation that the jar needs.

  private fun namespaceIn(dependencies: String, more: String = ""): String? {
    val repository = "maven(\"https://repo.papermc.io/repository/maven-public/\")"
    write(
        "build.gradle.kts",
        "plugins { `java-library` }\nrepositories { mavenCentral(); $repository }\n" +
            "dependencies { $dependencies }\n$more",
    )
    val jar = File(root, build { it.metadata() }.get().jarPath)
    return JarFile(jar).use {
      it.manifest.mainAttributes.getValue("paperweight-mappings-namespace")
    }
  }

  @Test
  fun `a jar that is built against Paper's API has Mojang's names, and no other`() {
    val paper = "(\"io.papermc.paper:paper-api:1.21.4-R0.1-SNAPSHOT\")"
    assertEquals("mojang", namespaceIn("compileOnly$paper"))
    assertEquals("mojang", namespaceIn("api$paper"))
    assertNull(namespaceIn(""))
    val other =
        "tasks.jar { manifest { attributes(\"paperweight-mappings-namespace\" to \"spigot\") } }"
    assertEquals("spigot", namespaceIn("compileOnly$paper", other), "the project knows better")
    // As with older versions of Shadow, whose jar takes on what this one says later.
    val shadow = "tasks.register<Jar>(\"shadowJar\") { archiveClassifier = \"all\" }"
    assertEquals("mojang", namespaceIn("compileOnly$paper", shadow))
    assertNull(namespaceIn("compileOnly$paper", "$other\n$shadow"), "and it is told no other")
  }

  @Test
  fun `the server's API may come from another project, unless this one names one itself`() {
    write("settings.gradle.kts", "rootProject.name = \"shop\"\ninclude(\"zcommon\")")
    write("gradle.properties", "org.gradle.configuration-cache=true")
    writeJar("repo/spigot-api-1.20.4-R0.1.jar")

    /** The version of the server that a build finds, and whose names its jar claims. */
    fun ofCommon(api: String, own: String = ""): Pair<String, String?> {
      write(
          "zcommon/build.gradle.kts",
          """
          plugins { `java-library` }
          repositories {
            maven("https://repo.papermc.io/repository/maven-public/")
            flatDir { dirs("../repo") }
          }
          dependencies { compileOnlyApi("$api") }
          """,
      )
      val local = "repositories { flatDir { dirs(\"repo\") } }"
      val names = namespaceIn("compileOnly(project(\":zcommon\")); $own", local)
      return build { it.metadata() }.get().paperVersion to names
    }

    val paper = "io.papermc.paper:paper-api:1.21.4-R0.1-SNAPSHOT"
    val spigot = ":spigot-api:1.20.4-R0.1"
    assertEquals("1.21.4" to "mojang", ofCommon(paper))
    assertEquals("1.20.4" to null, ofCommon(spigot))
    assertEquals("1.21.4" to "mojang", ofCommon(spigot, own = "compileOnly(\"$paper\")"))
  }
}
