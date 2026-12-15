import dev.detekt.gradle.extensions.DetektExtension

plugins {
  id("propel-dev.java")
  id("org.jetbrains.kotlin.jvm")
  id("propel-dev.gradle-scripts")
  id("dev.detekt")
}

configure<DetektExtension> {
  // Build on detekt's bundled defaults; the project's detekt.yml only overrides exceptions.
  // Without this flag the plugin runs with an empty ruleset and silently reports zero findings.
  buildUponDefaultConfig = true
  config.setFrom(rootProject.file("config/detekt/detekt.yml"))
}
