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
  implementation(libs.asm.analysis)
  implementation(libs.asm.util)
  implementation(libs.snakeyaml)
  runtimeOnly(libs.jline.terminal.jni)

  testImplementation(libs.junit.jupiter)
  testImplementation(libs.jline.terminal.jni) // For a pseudo terminal.
  testRuntimeOnly(libs.junit.platform.launcher)
}

val live = "live"

tasks.test {
  useJUnitPlatform { excludeTags(live) }
  // Not the one of whoever runs them, also for the programs that they start.
  environment("PROPEL_HOME", layout.buildDirectory.dir("test-home").get().asFile.path)
  // Not every hang can be interrupted: a read from a terminal can't.
  systemProperty("junit.jupiter.execution.timeout.thread.mode.default", "SEPARATE_THREAD")
}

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
  // `propel dev new` gives a new project the wrapper this build runs on.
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

// ── The release archive ─────────────────────────────────────────────
// bin/propel-dev (and bin/propel-dev.cmd), lib/propel-dev.jar and runtime/: a Java 21 runtime of
// its own, linked by jlink from the build's toolchain, so that no Java is needed on the PATH. Its
// modules are those in runtime-modules.txt, which `--doctor` checks the runtime against. jlink
// links for the machine it runs on: each platform's archive is built on that platform.

/** Links the runtime of the release archive. */
abstract class JlinkRuntime : DefaultTask() {
  @get:Input abstract val modules: ListProperty<String>

  @get:Nested abstract val launcher: Property<JavaLauncher>

  @get:OutputDirectory abstract val output: DirectoryProperty

  @get:Inject abstract val exec: ExecOperations

  @get:Inject abstract val files: FileSystemOperations

  @TaskAction
  fun link() {
    val out = output.get().asFile
    // jlink refuses to write into a directory that is there.
    files.delete { delete(out) }
    val home = launcher.get().metadata.installationPath.asFile
    val jlink =
        checkNotNull(
            home.resolve("bin").listFiles { f -> f.nameWithoutExtension == "jlink" }?.firstOrNull()
        ) {
          "$home has no jlink"
        }
    // Debian's openjdk-21-jdk leaves them to openjdk-21-jmods, and jlink then finds no module.
    check(home.resolve("jmods").isDirectory) { "$home has no jmods: jlink links from them" }
    exec.exec {
      commandLine(
          jlink,
          "--add-modules",
          modules.get().joinToString(","),
          "--strip-debug",
          "--no-man-pages",
          "--no-header-files",
          "--compress=zip-6",
          "--output",
          out,
      )
    }
  }
}

/** The target triple of this machine, as the release names its archives. */
fun hostTarget(): String {
  val os = System.getProperty("os.name").lowercase()
  val cpu = if (System.getProperty("os.arch") in listOf("aarch64", "arm64")) "aarch64" else "x86_64"
  return when {
    os.startsWith("windows") -> "$cpu-pc-windows-msvc"
    os.startsWith("mac") -> "$cpu-apple-darwin"
    else -> "$cpu-unknown-linux-gnu"
  }
}

val target = hostTarget()

/** Executables stay executable, and nothing is writable but by its owner. */
val keepModes =
    Action<FileCopyDetails> {
      permissions { unix(if (file.canExecute()) "rwxr-xr-x" else "rw-r--r--") }
    }

val jlinkRuntime =
    tasks.register<JlinkRuntime>("jlinkRuntime") {
      description = "Links the Java runtime that the release archive carries."
      modules =
          file("src/main/resources/runtime-modules.txt")
              .readLines()
              .map { it.trim() }
              .filter { it.isNotEmpty() }
      launcher = javaToolchains.launcherFor(java.toolchain)
      output = layout.buildDirectory.dir("jlink/runtime")
    }

val bundle =
    tasks.register<Sync>("bundle") {
      description = "Puts together what the release archive holds, in build/bundle."
      from("src/bundle")
      from(tasks.shadowJar) {
        into("lib")
        rename { "propel-dev.jar" }
      }
      from(jlinkRuntime) { into("runtime") }
      into(layout.buildDirectory.dir("bundle"))
      // Executables stay so, and jlink's read-only legal notices become writable for the next sync.
      eachFile(keepModes)
    }

val archiveName = "propel-dev-${project.version}-$target"

val bundleArchive =
    if (target.contains("windows")) {
      tasks.register<Zip>("bundleArchive") {
        from(bundle)
        archiveFileName = "$archiveName.zip"
        destinationDirectory = layout.buildDirectory.dir("dist")
      }
    } else {
      tasks.register<Tar>("bundleArchive") {
        from(bundle)
        compression = Compression.GZIP
        archiveFileName = "$archiveName.tar.gz"
        destinationDirectory = layout.buildDirectory.dir("dist")
      }
    }

bundleArchive.configure {
  description = "The release archive of this platform: build/dist/$archiveName.(tar.gz|zip)."
  group = "distribution"
  // The same bytes from the same sources. The launcher, java and jspawnhelper have to stay
  // executable, which Gradle's reproducible archives drop, and nothing is writable but by its
  // owner.
  isPreserveFileTimestamps = false
  isReproducibleFileOrder = true
  eachFile(keepModes)
  dirPermissions { unix("rwxr-xr-x") }
}
