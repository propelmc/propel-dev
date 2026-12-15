pluginManagement {
  repositories {
    gradlePluginPortal()
    mavenCentral()
  }
}

enableFeaturePreview("TYPESAFE_PROJECT_ACCESSORS")

rootProject.name = "propel-dev"

include("cli", "gradle-plugin", "companion-plugin", "agent")
