package dev.propelmc.cli.testing

import dev.propelmc.cli.config.PluginDescriptor
import dev.propelmc.cli.config.PluginJar
import dev.propelmc.cli.config.PluginSource
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Writes [file] as a jar with [entries], each by its path. */
internal fun writeJar(file: File, vararg entries: Pair<String, String>): File {
  file.parentFile.mkdirs()
  file.writeBytes(jarBytes(*entries))
  return file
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
