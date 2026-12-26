package dev.propelmc.cli.testing

import dev.propelmc.cli.config.PluginDescriptor
import dev.propelmc.cli.config.PluginJar
import dev.propelmc.cli.config.PluginSource
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Writes [file] as a jar with [entries], each by its path. */
internal fun writeJar(file: File, vararg entries: Pair<String, String>): File = file.apply {
  writeAtOnce(jarBytes(*entries))
}

/**
 * No session here waits until its files have been quiet for a while. A look in the middle of an
 * ordinary write would find an empty file, and the next one the whole of it: two saves for one.
 */
internal fun File.writeAtOnce(content: ByteArray) {
  parentFile.mkdirs()
  val whole = Files.createTempFile("whole", null) // Beside it, it would be one more change.
  Files.write(whole, content)
  Files.move(whole, toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
}

internal fun jarBytes(vararg entries: Pair<String, String>): ByteArray {
  val bytes = ByteArrayOutputStream()
  ZipOutputStream(bytes).use { zip ->
    for ((name, text) in entries) {
      zip.putNextEntry(ZipEntry(name))
      zip.write(text.toByteArray(Charsets.ISO_8859_1))
    }
  }
  return bytes.toByteArray()
}

/** A plugin as its jar was read, where nobody opens that. */
internal fun pluginJar(
    descriptor: PluginDescriptor,
    fileName: String = "${descriptor.name}.jar",
    source: PluginSource = PluginSource.Path("libs/$fileName"),
) = PluginJar(source, fileName, Path.of("libs", fileName), descriptor)
