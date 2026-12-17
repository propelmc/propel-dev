plugins {
  id("propel-dev.kotlin")
  `java-gradle-plugin`
  `maven-publish`
  // `publishPlugins` puts it on the Gradle Plugin Portal, from release.yml.
  alias(libs.plugins.plugin.publish)
}

dependencies {
  implementation(libs.gson)
  implementation(libs.snakeyaml)

  testImplementation(gradleTestKit())
  testImplementation(libs.junit.jupiter)
  testRuntimeOnly(libs.junit.platform.launcher)
}

gradlePlugin {
  website = "https://github.com/propelmc/propel-dev"
  vcsUrl = "https://github.com/propelmc/propel-dev"
  plugins {
    create("propel") {
      id = "dev.propelmc"
      implementationClass = "dev.propelmc.gradle.PropelPlugin"
      displayName = "Propel"
      description = "Generates plugin.yml and the build metadata propel-dev reads"
      tags = listOf("minecraft", "paper", "bukkit", "plugin", "propel")
    }
  }
}

publishing { repositories { mavenLocal() } }
