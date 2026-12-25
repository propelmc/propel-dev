import org.jetbrains.kotlin.gradle.tasks.KotlinCompile

plugins { id("propel-dev.minecraft-plugin") }

dependencies {
  compileOnly(libs.paper.api)
  implementation(libs.gson)

  testImplementation(libs.paper.api)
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

// It is compiled against one Paper and runs on others. OtherPapersTest looks up what it calls in
// the
// API of each of these. The first is the oldest that it can load a plugin into.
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
  tasks.test { jvmArgumentProviders += PaperApi(version, files(api)) }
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
