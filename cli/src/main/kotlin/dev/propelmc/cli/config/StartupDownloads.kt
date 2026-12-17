package dev.propelmc.cli.config

import java.io.IOException
import java.io.InputStream
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream

/**
 * Finds the plugins that download their own libraries as they start, as LuckPerms does, and so do
 * not come up without a network. One of their classes, or of those in a jar within theirs, has the
 * address of a repository of libraries.
 *
 * Mojang's downloads are none of these. BKCommonLib has their address, but comes up without them:
 * it gets Minecraft's client from there only for maps with its textures. Only on a server without
 * Mojang's names, as Paper was before 1.20.5, it cannot do without their mappings.
 *
 * A guess, as only running it would tell. A plugin that has the address for another reason is only
 * started once more than it would have to be. For one that has its own ways, `snapshot.bake = true`
 * in the recipe asks for that start.
 */
internal object StartupDownloads {
  private val ADDRESSES =
      listOf(
          "repo1.maven.org",
          "repo.maven.apache.org",
          "repo.maven.org",
          "maven-central.storage",
          "central.sonatype.com",
          "oss.sonatype.org",
          "repo.papermc.io",
          "libraries.minecraft.net",
          "jitpack.io",
      )
  private val ARCHIVES = setOf("jar", "jarinjar")

  /** Takes going through all of [jar]. True as well for one that cannot be read to its end. */
  fun isIn(jar: Path): Boolean =
      try {
        ZipFile(jar.toFile()).use(::isIn)
      } catch (_: IOException) {
        true
      } catch (_: IllegalArgumentException) {
        true // Java 21's word for a name in a nested jar that is not in UTF-8.
      }

  private fun isIn(jar: ZipFile): Boolean =
      jar.stream().parallel().anyMatch { entry ->
        when {
          entry.isClass -> jar.getInputStream(entry).use { hasAddress(it) }
          entry.isArchive -> jar.getInputStream(entry).use(::isInNested)
          else -> false
        }
      }

  private fun isInNested(jar: InputStream): Boolean {
    val entries = ZipInputStream(jar)
    return generateSequence { entries.nextEntry }.any { it.isClass && hasAddress(entries) }
  }

  private val ZipEntry.isClass
    get() = name.endsWith(".class")

  private val ZipEntry.isArchive
    get() = name.substringAfterLast('.').lowercase() in ARCHIVES

  /** A class file has its strings as they are, and one character per byte loses none of them. */
  private fun hasAddress(classFile: InputStream): Boolean {
    val text = String(classFile.readBytes(), Charsets.ISO_8859_1)
    return ADDRESSES.any(text::contains)
  }
}
