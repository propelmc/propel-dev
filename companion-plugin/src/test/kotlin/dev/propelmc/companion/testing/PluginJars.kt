package dev.propelmc.companion.testing

import java.io.File
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import java.util.logging.Handler
import java.util.logging.LogRecord
import java.util.logging.Logger

/**
 * Makes the [jar] of a plugin: the compiled class [main] and a `plugin.yml` that ends with [yml].
 * With [paperYml] it is Paper's, too.
 */
internal fun pluginJar(
    jar: File,
    name: String,
    yml: String = "",
    main: Class<*> = SamplePlugin::class.java,
    paperYml: String? = null,
): File {
  JarOutputStream(jar.outputStream()).use { out ->
    // Under its actual name: DevPluginClassLoader looks here before it asks its parent.
    out.putNextEntry(JarEntry(main.name.replace('.', '/') + ".class"))
    out.write(classBytes(main))
    out.putNextEntry(JarEntry("plugin.yml"))
    val version = if (yml.lines().any { it.startsWith("version:") }) "" else "version: 1.0\n"
    out.write("name: $name\nmain: ${main.name}\n$version$yml".toByteArray())
    if (paperYml != null) {
      out.putNextEntry(JarEntry("paper-plugin.yml"))
      out.write(paperYml.toByteArray())
    }
  }
  return jar
}

internal fun classBytes(type: Class<*>): ByteArray =
    type.classLoader.getResourceAsStream(type.name.replace('.', '/') + ".class")!!.use {
      it.readBytes()
    }

/** Leaves the list that says [names] were set aside in [directory], as after a first start. */
internal fun listAsWaiting(directory: File, vararg names: String) {
  directory.mkdirs()
  val list = names.joinToString(",", "[", "]") { """{"name":"$it","jar":"$it.jar"}""" }
  File(directory, "plugins.json").writeText(list)
}

/** A logger whose messages go [into] a list, and nowhere else. */
internal fun recordingLogger(into: MutableList<String>): Logger =
    Logger.getAnonymousLogger().apply {
      useParentHandlers = false
      addHandler(
          object : Handler() {
            override fun publish(record: LogRecord) {
              into += record.message
            }

            override fun flush() = Unit

            override fun close() = Unit
          }
      )
    }
