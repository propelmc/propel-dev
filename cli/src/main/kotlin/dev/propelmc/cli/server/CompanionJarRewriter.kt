package dev.propelmc.cli.server

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.time.LocalDateTime
import java.util.jar.JarEntry
import java.util.jar.JarInputStream
import java.util.jar.JarOutputStream

/**
 * Gives the companion's `plugin.yml` the `depend` and `softdepend` of the plugin under development.
 *
 * The plugin is loaded by the companion, so Paper never sees its dependencies and would be free to
 * enable them after the companion. Claiming them on the companion's behalf puts them first.
 *
 * The result depends on its inputs alone: the same companion and the same dependencies are the same
 * bytes, and so the same blob and the same base snapshot.
 */
object CompanionJarRewriter {
  private const val PLUGIN_YML = "plugin.yml"

  /** A local time, as zip stores it: an instant would be written in this machine's time zone. */
  private val FIXED_TIME = LocalDateTime.parse("1980-02-01T00:00")

  fun rewrite(companionJar: ByteArray, depend: List<String>, softdepend: List<String>): ByteArray {
    val output = ByteArrayOutputStream(companionJar.size)
    var rewritten = false
    JarInputStream(ByteArrayInputStream(companionJar)).use { source ->
      JarOutputStream(output).use { jar ->
        source.manifest?.let { manifest ->
          jar.write("META-INF/MANIFEST.MF") { manifest.write(jar) }
        }
        generateSequence { source.nextJarEntry }
            .forEach { entry ->
              jar.write(entry.name) {
                if (entry.name == PLUGIN_YML) {
                  rewritten = true
                  val yml = source.readBytes().toString(Charsets.UTF_8)
                  jar.write(injectDepends(yml, depend, softdepend).toByteArray())
                } else {
                  source.copyTo(jar)
                }
              }
            }
      }
    }
    require(rewritten) { "the companion jar has no $PLUGIN_YML" }
    return output.toByteArray()
  }

  private fun JarOutputStream.write(name: String, content: () -> Unit) {
    putNextEntry(JarEntry(name).apply { timeLocal = FIXED_TIME })
    content()
    closeEntry()
  }

  /**
   * Replaces the `depend:` and `softdepend:` lines of [original]. A line edit, because the only
   * input is the bundled companion's own `plugin.yml`, which lists both inline if at all.
   */
  internal fun injectDepends(
      original: String,
      depend: List<String>,
      softdepend: List<String>,
  ): String = buildString {
    original
        .trimEnd()
        .lineSequence()
        .filterNot { it.startsWith("depend:") || it.startsWith("softdepend:") }
        .forEach(::appendLine)
    if (depend.isNotEmpty()) appendLine("depend: [${depend.joinToString()}]")
    if (softdepend.isNotEmpty()) appendLine("softdepend: [${softdepend.joinToString()}]")
  }
}
