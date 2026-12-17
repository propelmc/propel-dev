plugins {
  id("propel-dev.kotlin")
  application
  id("com.gradleup.shadow")
}

// The Gradle Tooling API is only published here.
repositories { maven("https://repo.gradle.org/gradle/libs-releases") }

application {
  applicationName = "propel-dev"
  mainClass = "dev.propelmc.cli.PropelDevKt"
  applicationDefaultJvmArgs = listOf("--enable-native-access=ALL-UNNAMED")
}

dependencies {
  implementation(libs.clikt)
  implementation(libs.tomlj)
  // tomlj annotates its API with it, but its POM hides it from compilation.
  compileOnly(libs.checker.qual)
  implementation(libs.gradle.tooling.api)
  implementation(libs.gson)
  implementation(libs.slf4j.nop)
  implementation(libs.jline.terminal)
  implementation(libs.asm)
  implementation(libs.asm.util)
  implementation(libs.snakeyaml)
  runtimeOnly(libs.jline.terminal.jni)

  testImplementation(libs.junit.jupiter)
  testRuntimeOnly(libs.junit.platform.launcher)
}

val live = "live"

tasks.test { useJUnitPlatform { excludeTags(live) } }

// The tests that need a real Propel: they build a snapshot and start servers on this machine, with
// the Paper version of -PlivePaper and the network access of -PliveEgress (none or nat).
tasks.register<Test>("liveTest") {
  description = "Runs a session's steps against the Propel daemon on this machine."
  group = LifecycleBasePlugin.VERIFICATION_GROUP
  testClassesDirs = sourceSets.test.get().output.classesDirs
  classpath = sourceSets.test.get().runtimeClasspath
  useJUnitPlatform { includeTags(live) }
  testLogging { showStandardStreams = true }
  systemProperty("propel.live.output", layout.buildDirectory.dir("live").get().asFile.path)
  systemProperty("propel.live.paper", providers.gradleProperty("livePaper").getOrElse("26.3"))
  systemProperty("propel.live.egress", providers.gradleProperty("liveEgress").getOrElse("none"))
  outputs.upToDateWhen { false }
}

// The companion and the agent travel inside the CLI jar, which uploads them as blobs. They are
// renamed to .bin because Shadow unpacks every .jar it finds among the resources.
val embeddedJars =
    tasks.register<Sync>("embeddedJars") {
      from(project(":companion-plugin").tasks.named("shadowJar")) {
        rename { "propel-dev-companion.bin" }
      }
      from(project(":agent").tasks.named("jar")) { rename { "propel-dev-agent.bin" } }
      into(layout.buildDirectory.dir("embedded"))
    }

tasks.processResources {
  from(embeddedJars)
  // `propel create` gives a new project the wrapper this build runs on.
  into("gradle-wrapper") {
    from(rootDir.resolve("gradlew"), rootDir.resolve("gradlew.bat"))
    from(rootDir.resolve("gradle/wrapper")) { rename("gradle-wrapper.jar", "gradle-wrapper.bin") }
  }
}

tasks.shadowJar {
  archiveBaseName = "propel-dev-cli"
  archiveClassifier = ""
  archiveVersion = ""
  // Only the CLI's own manifest counts; a dependency's would shadow Implementation-Version.
  manifest { attributes("Implementation-Version" to project.version) }
}

// The distribution ships the shadow jar and its start scripts, not the per-dependency jars the
// `application` plugin would add.
tasks.startScripts { classpath = files(tasks.shadowJar.flatMap { it.archiveFile }) }

distributions { main { contents { from(tasks.shadowJar) { into("lib") } } } }

listOf(tasks.distZip, tasks.distTar).forEach { dist ->
  dist {
    eachFile {
      if (relativePath.pathString.contains("/lib/") && name != "propel-dev-cli.jar") exclude()
    }
  }
}

tasks.named("shadowDistZip") { enabled = false }

tasks.named("shadowDistTar") { enabled = false }
