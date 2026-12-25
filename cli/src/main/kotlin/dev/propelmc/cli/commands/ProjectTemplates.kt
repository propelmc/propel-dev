package dev.propelmc.cli.commands

import dev.propelmc.cli.Versions

/** The code and the build of a new project. */
internal object ProjectTemplates {
  /** How the answer of its command ends, whatever the plugin is called. */
  const val IS_RUNNING = "is running"

  fun buildGradle(spec: ProjectSpec): String {
    val plugins =
        if (spec.kotlin)
            listOf(
                "kotlin(\"jvm\") version \"${Versions.KOTLIN}\"",
                // Bundles the Kotlin standard library, which no server ships.
                "id(\"com.gradleup.shadow\") version \"${Versions.SHADOW}\"",
            )
        else listOf("java")
    val paperApi = "io.papermc.paper:paper-api:${Versions.paperApi(spec.paper.version)}"
    val mockbukkit = Versions.mockbukkit(spec.paper.version)
    val testDependencies =
        listOfNotNull(
            "testImplementation(\"$paperApi\")".takeIf { mockbukkit != null },
            mockbukkit?.let { "testImplementation(\"$it\")" },
            "testImplementation(\"org.junit.jupiter:junit-jupiter:${Versions.JUNIT}\")",
            "testRuntimeOnly(\"org.junit.platform:junit-platform-launcher\")",
        )
    val java = Versions.java(spec.paper.version)
    val toolchain =
        if (spec.kotlin) "kotlin { jvmToolchain($java) }"
        else "java { toolchain { languageVersion = JavaLanguageVersion.of($java) } }"
    return """
      |plugins {
      |${indent(plugins)}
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
      |tasks.processResources {
      |    val version = project.version
      |    inputs.property("version", version)
      |    filesMatching("plugin.yml") { expand("version" to version) }
      |}
      |
      |// The classes use Mojang's names for Minecraft's own, so Paper has nothing to translate.
      |tasks.jar { manifest { attributes("paperweight-mappings-namespace" to "mojang") } }
      |
      |tasks.test { useJUnitPlatform() }
      |"""
        .trimMargin()
  }

  fun settingsGradle(projectName: String): String =
      """
      |plugins {
      |    // Downloads the JDK the build asks for when this machine does not have it.
      |    id("org.gradle.toolchains.foojay-resolver-convention") version "${Versions.FOOJAY}"
      |}
      |
      |rootProject.name = "$projectName"
      |"""
          .trimMargin()

  /**
   * Gradle puts the build's version in, and so reads the rest as a template, too. Names are in
   * quotes, as `on` and `null` are no text in YAML.
   */
  fun pluginYml(spec: ProjectSpec): String =
      """
      |name: '${spec.className}'
      |version: '${'$'}{version}'
      |main: ${spec.packageName}.${spec.className}
      |api-version: '${MINOR_VERSION.find(spec.paper.version)?.value}'
      |authors: [${yamlInTemplate(spec.author)}]
      |
      |commands:
      |  '${spec.command}':
      |    description: Says that the plugin runs
      |"""
          .trimMargin()

  fun mainClass(spec: ProjectSpec): String = if (spec.kotlin) kotlinMain(spec) else javaMain(spec)

  /** A string of the plugin's code: its name, and [what] it says of itself. */
  private fun says(spec: ProjectSpec, what: String) = literal("${spec.displayName} $what")

  private fun kotlinMain(spec: ProjectSpec): String =
      """
      |package ${spec.packageName}
      |
      |import org.bukkit.command.Command
      |import org.bukkit.command.CommandSender
      |import org.bukkit.plugin.java.JavaPlugin
      |
      |// open, because MockBukkit loads the plugin through a subclass in tests.
      |open class ${spec.className} : JavaPlugin() {
      |    override fun onEnable() {
      |        saveDefaultConfig()
      |        logger.info(${says(spec, "enabled!")})
      |    }
      |
      |    override fun onDisable() {
      |        logger.info(${says(spec, "disabled!")})
      |    }
      |
      |    // /${spec.command}, which plugin.yml declares.
      |    override fun onCommand(
      |        sender: CommandSender,
      |        command: Command,
      |        label: String,
      |        args: Array<String>,
      |    ): Boolean {
      |        sender.sendMessage(${says(spec, "$IS_RUNNING.")})
      |        return true
      |    }
      |}
      |"""
          .trimMargin()

  private fun javaMain(spec: ProjectSpec): String =
      """
      |package ${spec.packageName};
      |
      |import org.bukkit.command.Command;
      |import org.bukkit.command.CommandSender;
      |import org.bukkit.plugin.java.JavaPlugin;
      |
      |public class ${spec.className} extends JavaPlugin {
      |    @Override
      |    public void onEnable() {
      |        saveDefaultConfig();
      |        getLogger().info(${says(spec, "enabled!")});
      |    }
      |
      |    @Override
      |    public void onDisable() {
      |        getLogger().info(${says(spec, "disabled!")});
      |    }
      |
      |    // /${spec.command}, which plugin.yml declares.
      |    @Override
      |    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
      |        sender.sendMessage(${says(spec, "$IS_RUNNING.")});
      |        return true;
      |    }
      |}
      |"""
          .trimMargin()

  /** Null when there is no MockBukkit for the Paper version, and so no server to test against. */
  fun testClass(spec: ProjectSpec): String? =
      when {
        Versions.mockbukkit(spec.paper.version) == null -> null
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

  /** `1.21` for `1.21.11`: the plugin then loads on all of these. */
  private val MINOR_VERSION = Regex("""^\d+\.\d+""")

  /** Text in quotes for YAML, in a file that Gradle expands. */
  private fun yamlInTemplate(text: String): String =
      text
          .map { char ->
            when {
              char == '"' || char == '\\' -> "\\$char"
              char < ' ' -> "\\u%04x".format(char.code)
              else -> "$char"
            }
          }
          .joinToString("", "\"", "\"")
          .replace("\\", "\\\\")
          .replace("$", "\\$")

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
