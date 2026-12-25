package dev.propelmc.companion.host

import java.io.File
import org.bukkit.Server

/**
 * Newer Papers bring spark, and pass over the plugin's jar unless they are told to prefer it. So
 * there is nothing wrong with a server that does not run it. **Mirrors Paper's
 * `FileProviderSource`.**
 */
internal class BundledSpark(server: Server) {
  private val isThere =
      try {
        Class.forName("io.papermc.paper.SparksFly", true, server.javaClass.classLoader)
            .getMethod("isPluginPreferred")
            .invoke(null) == false
      } catch (_: ReflectiveOperationException) {
        false // An older one, which has none of its own.
      }

  /** Whether Paper leaves [jar] alone, as it has the same itself. */
  fun isIn(jar: File): Boolean = isThere && JarDescriptor.read(jar)?.main == PLUGIN

  private companion object {
    const val PLUGIN = "me.lucko.spark.bukkit.BukkitSparkPlugin"
  }
}
