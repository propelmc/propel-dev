plugins {
  id("propel-dev.kotlin")
  `java-gradle-plugin`
  `maven-publish`
}

dependencies {
  implementation(libs.gson)
  implementation(libs.snakeyaml)

  testImplementation(gradleTestKit())
  testImplementation(libs.junit.jupiter)
  testRuntimeOnly(libs.junit.platform.launcher)
}

gradlePlugin {
  plugins {
    create("propel") {
      id = "dev.propelmc"
      implementationClass = "dev.propelmc.gradle.PropelPlugin"
      displayName = "Propel"
      description = "Generates plugin.yml and the build metadata propel-dev reads"
    }
  }
}

publishing { repositories { mavenLocal() } }
