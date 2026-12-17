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

// Everything in the CLI is internal to it.
tasks.named<KotlinCompile>("compileTestKotlin") {
  friendPaths.from(project(":cli").tasks.named("jar"))
}

tasks.shadowJar {
  archiveBaseName = "propel-dev-companion"
  archiveClassifier = ""
  archiveVersion = ""
}
