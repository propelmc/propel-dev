pluginManagement {
  repositories {
    gradlePluginPortal()
    mavenCentral()
  }
}

// A missing Java 21 toolchain (the build's, and the runtime `jlinkRuntime` bundles) is downloaded.
plugins { id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0" }

enableFeaturePreview("TYPESAFE_PROJECT_ACCESSORS")

rootProject.name = "propel-dev"

include("cli", "gradle-plugin", "companion-plugin", "agent")
