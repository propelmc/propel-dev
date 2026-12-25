package dev.propelmc.cli.gradle

import java.io.File

/** Finds the Minecraft version an existing project compiles against, without running its build. */
internal object PaperVersionDetector {
  private val FILES =
      listOf("build.gradle.kts", "build.gradle", "gradle/libs.versions.toml", "gradle.properties")

  /** `1.21.11-R0.1-SNAPSHOT`, `26.3.build.277-stable`, `[26.3.build,)`. */
  private val VERSION =
      Regex("""(?<![\w.])(\d+\.\d+(?:\.\d+)?(?:-(?:pre|rc)-?\d+)?)(?:-R\d|\.build\b)""")

  /**
   * The files of the build's root count too, as they often have the versions of all its projects.
   * Null when no line about Paper names a version.
   */
  fun detect(projectDir: File): String? =
      listOfNotNull(projectDir, ProjectFiles.rootOf(projectDir))
          .flatMap { dir -> FILES.map { File(dir, it) } }
          .filter { it.isFile }
          .firstNotNullOfOrNull { file ->
            file
                .readLines()
                .filter { it.contains("paper", ignoreCase = true) }
                .firstNotNullOfOrNull(::versionIn)
          }

  /** The Minecraft version in [text], such as the version of Paper's API. */
  fun versionIn(text: String): String? = VERSION.find(text)?.groupValues?.get(1)
}
