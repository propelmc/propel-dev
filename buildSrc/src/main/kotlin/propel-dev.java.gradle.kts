plugins { java }

group = "dev.propelmc"

version = "0.2.1"

repositories { mavenCentral() }

java { toolchain { languageVersion = JavaLanguageVersion.of(21) } }

tasks.withType<Test> {
  useJUnitPlatform()
  // Disable ANSI colors in test output so visual regression assertions read as plain text.
  environment("NO_COLOR", "1")
}

// One that hangs fails, and says where. The longest takes some seconds.
tasks.test { systemProperty("junit.jupiter.execution.timeout.default", "5 m") }
