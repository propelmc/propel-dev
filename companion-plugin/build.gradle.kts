import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.dsl.jvm.JvmTargetValidationMode
import org.jetbrains.kotlin.gradle.tasks.KotlinCompile

plugins { id("propel-dev.minecraft-plugin") }

dependencies {
  compileOnly(libs.paper.api)
  compileOnly(libs.netty.transport) // The server has it, in a version of its own.
  implementation(libs.gson)

  testImplementation(libs.paper.api)
  testImplementation(libs.netty.transport)
  testImplementation(libs.junit.jupiter)
  testRuntimeOnly(libs.junit.platform.launcher)
  testImplementation(libs.mockbukkit)
  // Tests synthesize bytecode fixtures with ASM; production ships none (the classifier that
  // consumes bytecode lives CLI-side).
  testImplementation(libs.asm)
  testImplementation(libs.asm.util)
  // The modules share no code, so only running one against the other shows that they speak the same
  // protocol.
  testImplementation(project(":cli")) { isTransitive = false }
  testRuntimeOnly(project(":agent"))
}

// OtherPapersTest looks up in the API of each what the companion calls. The first is the oldest
// that it can load a plugin into.
val otherPapers =
    listOf("1.19.4", "1.20.4", "1.20.6", "1.21.1", "1.21.4").map { "$it-R0.1-SNAPSHOT" } +
        "26.3.build.277-stable"

class PaperApi(@get:Input val version: String, @get:Classpath val jars: FileCollection) :
    CommandLineArgumentProvider {
  override fun asArguments() = listOf("-DpaperApi.$version=${jars.asPath}")
}

for (version in otherPapers) {
  val api =
      configurations.create("paper-$version") {
        isCanBeConsumed = false
        attributes {
          attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage.JAVA_API))
          attribute(TargetJvmVersion.TARGET_JVM_VERSION_ATTRIBUTE, 25)
        }
      }
  dependencies.add(api.name, "io.papermc.paper:paper-api:$version")
  // Each server has a netty beside its API: 4.1.82 or newer, and since 26 a 4.2.
  val netty = if (version.startsWith("1.")) "4.1.82.Final" else "4.2.16.Final"
  dependencies.add(api.name, "io.netty:netty-transport:$netty")
  tasks.test { jvmArgumentProviders += PaperApi(version, files(api)) }
}

// The folder that the companion keeps other plugins in stays there after a server's end.
tasks.test { systemProperty("java.io.tmpdir", temporaryDir.path) }

// Papers before 1.20.5 look into each plugin's classes with a library that knows Java 17's and none
// newer, and log an error for every single one.
tasks.compileKotlin {
  jvmTargetValidationMode = JvmTargetValidationMode.IGNORE // compileJava has nothing to compile.
  compilerOptions {
    jvmTarget = JvmTarget.JVM_17
    freeCompilerArgs.add("-Xjdk-release=17")
  }
}

// Everything in the CLI is internal to it.
tasks.named<KotlinCompile>("compileTestKotlin") {
  friendPaths.from(project(":cli").tasks.named("jar"))
}

tasks.shadowJar {
  archiveBaseName = "propel-dev-companion"
  archiveClassifier = ""
  archiveVersion = ""
}
