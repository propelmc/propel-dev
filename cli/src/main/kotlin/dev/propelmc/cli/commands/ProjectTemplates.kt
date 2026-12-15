package dev.propelmc.cli.commands

import dev.propelmc.cli.Versions
import java.io.File

internal object ProjectTemplates {

  /**
   * Lets a project resolve the `dev.propelmc` Gradle plugin from `~/.m2`. Shared between new
   * projects and [InitCommand].
   */
  val PLUGIN_MANAGEMENT_BLOCK =
      """
      |pluginManagement {
      |    repositories {
      |        mavenLocal()
      |        gradlePluginPortal()
      |    }
      |}
      |
      |"""
          .trimMargin()

  /**
   * Whether this version's Gradle plugin was published to the local Maven repository, as a
   * development checkout does. A released one is on the Gradle Plugin Portal.
   */
  fun gradlePluginInMavenLocal(): Boolean =
      File(
              System.getProperty("user.home"),
              ".m2/repository/dev/propelmc/dev.propelmc.gradle.plugin/${Versions.propelDev()}",
          )
          .isDirectory

  fun buildGradle(spec: ProjectSpec): String {
    val plugins =
        if (spec.kotlin)
            listOf(
                "kotlin(\"jvm\") version \"${Versions.KOTLIN}\"",
                // Bundles the Kotlin standard library, which no server ships.
                "id(\"com.gradleup.shadow\") version \"${Versions.SHADOW}\"",
            )
        else listOf("java")
    val paperApi = "io.papermc.paper:paper-api:${Versions.paperApi(spec.paperVersion)}"
    val mockbukkit = Versions.mockbukkit(spec.paperVersion)
    val testDependencies =
        listOfNotNull(
            "testImplementation(\"$paperApi\")".takeIf { mockbukkit != null },
            mockbukkit?.let { "testImplementation(\"$it\")" },
            "testImplementation(\"org.junit.jupiter:junit-jupiter:${Versions.JUNIT}\")",
            "testRuntimeOnly(\"org.junit.platform:junit-platform-launcher\")",
        )
    val java = Versions.java(spec.paperVersion)
    val toolchain =
        if (spec.kotlin) "kotlin { jvmToolchain($java) }"
        else "java { toolchain { languageVersion = JavaLanguageVersion.of($java) } }"
    return """
      |plugins {
      |${indent(plugins + "id(\"dev.propelmc\") version \"${Versions.propelDev()}\"")}
      |}
      |
      |group = "${spec.packageName}"
      |version = "1.0.0"
      |
      |$toolchain
      |
      |repositories {
      |    mavenCentral()
      |    maven("https://repo.papermc.io/repository/maven-public/")
      |}
      |
      |dependencies {
      |    compileOnly("$paperApi")
      |
      |${indent(testDependencies)}
      |}
      |
      |propel {
      |    mainClass = "${spec.packageName}.${spec.className}"
      |    pluginName = "${spec.className}"
      |    authors = listOf(${literal(spec.author)})
      |}
      |
      |tasks.test { useJUnitPlatform() }
      |"""
        .trimMargin()
  }

  fun settingsGradle(projectName: String): String =
      (if (gradlePluginInMavenLocal()) PLUGIN_MANAGEMENT_BLOCK else "") +
          """
          |plugins {
          |    // Downloads the JDK the build asks for when this machine does not have it.
          |    id("org.gradle.toolchains.foojay-resolver-convention") version "${Versions.FOOJAY}"
          |}
          |
          |rootProject.name = "$projectName"
          |"""
              .trimMargin()

  fun mainClass(spec: ProjectSpec): String {
    val enabled = literal("${spec.displayName} enabled!")
    val disabled = literal("${spec.displayName} disabled!")
    return if (spec.kotlin)
        """
        |package ${spec.packageName}
        |
        |import org.bukkit.plugin.java.JavaPlugin
        |
        |// open, because MockBukkit loads the plugin through a subclass in tests.
        |open class ${spec.className} : JavaPlugin() {
        |    override fun onEnable() {
        |        saveDefaultConfig()
        |        logger.info($enabled)
        |    }
        |
        |    override fun onDisable() {
        |        logger.info($disabled)
        |    }
        |}
        |"""
            .trimMargin()
    else
        """
        |package ${spec.packageName};
        |
        |import org.bukkit.plugin.java.JavaPlugin;
        |
        |public class ${spec.className} extends JavaPlugin {
        |    @Override
        |    public void onEnable() {
        |        saveDefaultConfig();
        |        getLogger().info($enabled);
        |    }
        |
        |    @Override
        |    public void onDisable() {
        |        getLogger().info($disabled);
        |    }
        |}
        |"""
            .trimMargin()
  }

  /** Null when there is no MockBukkit for the Paper version, and so no server to test against. */
  fun testClass(spec: ProjectSpec): String? =
      when {
        Versions.mockbukkit(spec.paperVersion) == null -> null
        spec.kotlin -> kotlinTest(spec)
        else -> javaTest(spec)
      }

  private fun kotlinTest(spec: ProjectSpec): String =
      """
      |package ${spec.packageName}
      |
      |import org.junit.jupiter.api.AfterEach
      |import org.junit.jupiter.api.Assertions.assertTrue
      |import org.junit.jupiter.api.BeforeEach
      |import org.junit.jupiter.api.Test
      |import org.mockbukkit.mockbukkit.MockBukkit
      |
      |class ${spec.className}Test {
      |    private lateinit var plugin: ${spec.className}
      |
      |    @BeforeEach
      |    fun setUp() {
      |        MockBukkit.mock()
      |        plugin = MockBukkit.load(${spec.className}::class.java)
      |    }
      |
      |    @AfterEach
      |    fun tearDown() {
      |        MockBukkit.unmock()
      |    }
      |
      |    @Test
      |    fun pluginEnables() {
      |        assertTrue(plugin.isEnabled)
      |    }
      |}
      |"""
          .trimMargin()

  private fun javaTest(spec: ProjectSpec): String =
      """
      |package ${spec.packageName};
      |
      |import static org.junit.jupiter.api.Assertions.assertTrue;
      |
      |import org.junit.jupiter.api.AfterEach;
      |import org.junit.jupiter.api.BeforeEach;
      |import org.junit.jupiter.api.Test;
      |import org.mockbukkit.mockbukkit.MockBukkit;
      |
      |class ${spec.className}Test {
      |    private ${spec.className} plugin;
      |
      |    @BeforeEach
      |    void setUp() {
      |        MockBukkit.mock();
      |        plugin = MockBukkit.load(${spec.className}.class);
      |    }
      |
      |    @AfterEach
      |    void tearDown() {
      |        MockBukkit.unmock();
      |    }
      |
      |    @Test
      |    void pluginEnables() {
      |        assertTrue(plugin.isEnabled());
      |    }
      |}
      |"""
          .trimMargin()

  val GITIGNORE =
      """
      |# Build
      |build/
      |.gradle/
      |.kotlin/
      |
      |# IDE
      |.idea/
      |*.iml
      |.vscode/
      |
      |# OS
      |.DS_Store
      |
      |# Propel Dev
      |.propel/
      |"""
          .trimMargin()

  fun readme(displayName: String): String =
      """
      |# $displayName
      |
      |A Paper plugin.
      |
      |## Develop
      |
      |```bash
      |propel dev
      |```
      |
      |`propel.toml` describes the server it runs on. Commit it together with `propel.lock`.
      |
      |## Test and build
      |
      |```bash
      |./gradlew build
      |```
      |
      |The plugin's jar is in `build/libs/`.
      |"""
          .trimMargin()

  private fun indent(lines: List<String>): String = lines.joinToString("\n") { "    $it" }

  /** A string literal, in Java and Kotlin alike: names are free text. */
  private fun literal(text: String): String =
      text
          .map { char ->
            when (char) {
              '"',
              '\\' -> "\\$char"
              // Kotlin would read a template; Java and Kotlin both read the escape.
              '$' -> "\\u0024"
              // Java reads a \u escape before it looks for the end of the line.
              '\n' -> "\\n"
              '\r' -> "\\r"
              else -> if (char < ' ') "\\u%04x".format(char.code) else "$char"
            }
          }
          .joinToString("", "\"", "\"")
}
