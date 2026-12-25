package dev.propelmc.cli

import java.lang.module.ModuleDescriptor.Version

/** The versions a new project is created with. Each is the project's to change afterwards. */
internal object Versions {
  /** What a new project was tried with, and `:cli:liveTest` passes on. The newest is first. */
  val PAPER = listOf("26.3", "1.21.11")

  /** For a new project. */
  val PAPER_DEFAULT = PAPER.first()

  /**
   * For a project that is there and doesn't say which Paper it is for. This one stays: on a newer
   * Paper, its dev world would be converted, and no longer open on this one.
   */
  const val PAPER_UNNAMED = "1.21.11"

  const val KOTLIN = "2.3.20"
  const val SHADOW = "9.4.1"
  const val JUNIT = "6.0.3"
  const val FOOJAY = "1.0.0"

  /** The GitHub action that installs Propel, which by itself takes the newest release of all. */
  const val PROPEL_ACTION = "v0.1.4"

  /** From 26.1 on, Paper versions are calendar years and need Java 25. */
  private const val FIRST_CALENDAR_MAJOR = 26
  private const val CALENDAR_JAVA = 25
  private const val JAVA_BEFORE = 21
  private const val OLDEST_JAVA = 17
  private val FIRST_ON_JAVA_21 = Version.parse("1.20.5")

  /** MockBukkit publishes one artifact per Minecraft line. */
  private val MOCKBUKKIT =
      mapOf("1.21" to "4.108.0", "26.1.2" to "4.115.0", "26.2" to "4.117.0", "26.3" to "4.134.1")

  /** This CLI's own version, from its jar's manifest; `dev` when run from class files. */
  fun propelDev(): String = Versions::class.java.`package`?.implementationVersion ?: "dev"

  /** The `paper-api` version to compile against: the newest build of a calendar version. */
  fun paperApi(minecraft: String): String =
      if (isCalendar(minecraft)) "$minecraft.build.+" else "$minecraft-R0.1-SNAPSHOT"

  /** The Java that [minecraft] needs, and so the newest that its server can load a plugin for. */
  fun java(minecraft: String): Int =
      when {
        isCalendar(minecraft) -> CALENDAR_JAVA
        Version.parse(minecraft) >= FIRST_ON_JAVA_21 -> JAVA_BEFORE
        else -> OLDEST_JAVA
      }

  /** MockBukkit's coordinates for [minecraft], or null when it has no release for it. */
  fun mockbukkit(minecraft: String): String? {
    val line =
        if (isCalendar(minecraft)) minecraft else minecraft.split('.').take(2).joinToString(".")
    return MOCKBUKKIT[line]?.let { "org.mockbukkit.mockbukkit:mockbukkit-v$line:$it" }
  }

  private fun isCalendar(minecraft: String): Boolean =
      (minecraft.substringBefore('.').toIntOrNull() ?: 0) >= FIRST_CALENDAR_MAJOR
}
