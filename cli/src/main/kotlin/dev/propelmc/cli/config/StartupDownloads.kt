package dev.propelmc.cli.config

import java.io.InputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream

/**
 * Finds the plugins that download something themselves as they start, which takes a network: their
 * libraries, as LuckPerms does, or Minecraft's client for its textures, as BKCommonLib does. One of
 * their classes, or of those in a jar within theirs, has the address of a Maven repository or of
 * Mojang's downloads.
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
          "launcher.mojang.com",
          "launchermeta.mojang.com",
          "piston-data.mojang.com",
          "piston-meta.mojang.com",
      )
  private val ARCHIVES = setOf("jar", "jarinjar")

  fun isIn(jar: ZipFile): Boolean =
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
