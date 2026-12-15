// Pure Java module — no Kotlin, no Shadow.
// Produces a minimal JAR with the correct agent manifest.

plugins {
  id("propel-dev.java")
  // Pure-Java modules get no ktfmt from propel-dev.kotlin; this keeps their build script checked.
  id("propel-dev.gradle-scripts")
}

dependencies {
  testImplementation(libs.junit.jupiter)
  testRuntimeOnly(libs.junit.platform.launcher)
}

tasks.jar {
  archiveBaseName = "propel-dev-agent"
  archiveClassifier = ""
  archiveVersion = ""
  manifest {
    attributes(
        "Premain-Class" to "dev.propelmc.agent.PropelDevAgent",
        "Can-Redefine-Classes" to "true",
        "Can-Retransform-Classes" to "true",
    )
  }
}
