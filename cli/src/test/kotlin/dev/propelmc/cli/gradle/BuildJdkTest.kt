package dev.propelmc.cli.gradle

import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.DisabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir

@DisabledOnOs(OS.WINDOWS, disabledReason = "makes POSIX executables and splits the PATH on ':'")
class BuildJdkTest {

  @TempDir lateinit var temp: Path
  private val project by lazy { Files.createDirectories(temp.resolve("project")).toFile() }
  private val gradleHome by lazy { temp.resolve("gradle-home") }
  private var env = mapOf<String, String>()
  private var macAnswer: String? = null
  private var asked = 0

  private fun choose(isJdk: Boolean = false, os: String = "Linux") =
      BuildJdk(
              project,
              { (mapOf("GRADLE_USER_HOME" to gradleHome.toString()) + env)[it] },
              os,
              isJdk,
              Path.of("/opt/runtime"),
          ) {
            asked++
            macAnswer
          }
          .choose()

  /** A Java installation at [name]: `bin/java` and a `release` file. */
  private fun jdk(name: String, release: Boolean = true): Path {
    val home = temp.resolve(name)
    val java = Files.createDirectories(home.resolve("bin")).resolve("java")
    Files.writeString(java, "#!/bin/sh\n")
    Files.setPosixFilePermissions(java, PosixFilePermissions.fromString("rwxr-xr-x"))
    if (release) Files.writeString(home.resolve("release"), "JAVA_VERSION=\"21\"\n")
    return home
  }

  private fun home(choice: BuildJdk.Choice) =
      assertInstanceOf(BuildJdk.Choice.Home::class.java, choice)

  @Test
  fun `a JDK runs Gradle itself`() {
    env = mapOf("JAVA_HOME" to jdk("other").toString())
    val choice = assertInstanceOf(BuildJdk.Choice.Default::class.java, choose(isJdk = true))
    assertEquals("this JVM, /opt/runtime", choice.source)
  }

  @Test
  fun `a build that names its own JVM is left to Gradle`() {
    env = mapOf("JAVA_HOME" to jdk("other").toString())
    File(project, BuildJdk.DAEMON_JVM)
        .apply { parentFile.mkdirs() }
        .writeText("toolchainVersion=21\n")
    assertEquals(
        BuildJdk.DAEMON_JVM,
        assertInstanceOf(BuildJdk.Choice.Default::class.java, choose()).source,
    )
  }

  @Test
  fun `so is one whose properties, or the user's, name a java home`() {
    File(project, "gradle.properties").writeText("org.gradle.java.home=/jdk\n")
    assertEquals(
        File(project, "gradle.properties").path,
        assertInstanceOf(BuildJdk.Choice.Default::class.java, choose()).source,
    )
    File(project, "gradle.properties").writeText("org.gradle.jvmargs=-Xmx1g\n")
    Files.createDirectories(gradleHome)
    Files.writeString(gradleHome.resolve("gradle.properties"), "org.gradle.java.home=/jdk\n")
    assertEquals(
        gradleHome.resolve("gradle.properties").toString(),
        assertInstanceOf(BuildJdk.Choice.Default::class.java, choose()).source,
    )
  }

  @Test
  fun `properties that cannot be read name nothing`() {
    File(project, "gradle.properties").writeText("org.gradle.java.home=\\u12\n")
    File(gradleHome.toFile(), "gradle.properties").mkdirs() // A directory: not a file to read.
    assertSame(BuildJdk.Choice.Missing, choose())
  }

  @Test
  fun `JAVA_HOME comes first, then java on the PATH`() {
    val fromHome = jdk("from-home")
    val onPath = jdk("on-path")
    env = mapOf("JAVA_HOME" to "$fromHome", "PATH" to "relative:${onPath.resolve("bin")}")
    assertEquals(fromHome to "JAVA_HOME", home(choose()).let { it.path to it.source })

    env = mapOf("JAVA_HOME" to "${temp.resolve("nothing")}", "PATH" to "${onPath.resolve("bin")}")
    assertEquals(onPath to "java on the PATH", home(choose()).let { it.path to it.source })
  }

  @Test
  fun `java on the PATH is followed to its installation`() {
    val real = jdk("real")
    val links = Files.createDirectories(temp.resolve("usr/bin"))
    Files.createSymbolicLink(links.resolve("java"), real.resolve("bin/java"))
    env = mapOf("PATH" to "\"$links\"")
    assertEquals(real.toRealPath(), home(choose()).path)
  }

  @Test
  fun `a stub without a release file is no installation`() {
    env = mapOf("PATH" to "${jdk("stub", release = false).resolve("bin")}")
    assertSame(BuildJdk.Choice.Missing, choose())
  }

  @Test
  fun `macOS is asked last, and only on a Mac`() {
    macAnswer = jdk("mac").toString()
    assertSame(BuildJdk.Choice.Missing, choose())
    assertEquals(0, asked)
    assertEquals("/usr/libexec/java_home", home(choose(os = "Mac OS X")).source)
    macAnswer = null
    assertSame(BuildJdk.Choice.Missing, choose(os = "Mac OS X"))
  }

  @Test
  fun `the user's home holds Gradle's properties without GRADLE_USER_HOME`() {
    val userHome = Files.createDirectories(temp.resolve("user"))
    Files.createDirectories(userHome.resolve(".gradle"))
    Files.writeString(userHome.resolve(".gradle/gradle.properties"), "org.gradle.java.home=/j\n")
    val choice =
        BuildJdk(
                project,
                mapOf("HOME" to "$userHome", "GRADLE_USER_HOME" to " ")::get,
                "Linux",
                false,
            )
            .choose()
    assertEquals(
        userHome.resolve(".gradle/gradle.properties").toString(),
        assertInstanceOf(BuildJdk.Choice.Default::class.java, choice).source,
    )
  }

  @Test
  fun `a machine without java_home is asked in vain`() {
    val choice = BuildJdk(project, { null }, "Mac OS X", isJdk = false).choose()
    assertSame(BuildJdk.Choice.Missing, choice)
  }

  @Test
  fun `this JVM is what the tests run on`() {
    // Gradle's test JVM is a full JDK: the defaults find the compiler.
    assertInstanceOf(BuildJdk.Choice.Default::class.java, BuildJdk(project).choose())
  }
}
