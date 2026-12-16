package dev.propelmc.companion

import io.papermc.paper.plugin.provider.classloader.ConfiguredPluginClassLoader
import java.io.File
import java.lang.reflect.Proxy
import java.time.Duration
import org.bukkit.plugin.Plugin
import org.bukkit.plugin.PluginManager
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/**
 * Guards the cross-plugin fallback in [DevPluginClassLoader.loadClass] against unbounded recursion.
 *
 * Two dev loaders that each list the other's plugin form an A→B→A cycle when asked for a class
 * neither can provide. Before the reentrancy guard this overflowed the stack; it must now unwind to
 * a plain [ClassNotFoundException].
 *
 * Paper closes the same circle by another way: the dev loader's parent is the companion's own
 * loader, which asks every loader that Paper knows, and enabling the plugin makes the dev loader
 * one of them.
 */
class DevPluginClassLoaderCrossPluginTest {

  /** A [PluginManager] whose only meaningful method is `getPlugins()`. */
  private fun pmReturning(plugins: () -> Array<Plugin>): PluginManager =
      Proxy.newProxyInstance(javaClass.classLoader, arrayOf(PluginManager::class.java)) {
          _,
          method,
          _ ->
        if (method.name == "getPlugins") plugins() else null
      } as PluginManager

  /**
   * A no-op [Plugin] whose runtime class is defined by [loader] (so its classLoader is [loader]).
   */
  private fun pluginLoadedBy(loader: ClassLoader): Plugin =
      Proxy.newProxyInstance(loader, arrayOf(Plugin::class.java)) { _, _, _ -> null } as Plugin

  @Test
  fun `cross-plugin fallback for an absent class terminates instead of recursing forever`() {
    val parent = javaClass.classLoader
    lateinit var a: DevPluginClassLoader
    lateinit var b: DevPluginClassLoader
    // Mutually-referential: A lists a plugin loaded by B, B lists a plugin loaded by A.
    val pmA = pmReturning { arrayOf(pluginLoadedBy(b)) }
    val pmB = pmReturning { arrayOf(pluginLoadedBy(a)) }
    a = DevPluginClassLoader(emptyArray(), parent, pmA)
    b = DevPluginClassLoader(emptyArray(), parent, pmB)

    // Without the guard, A→B→A→… overflows the stack. With it, the search unwinds cleanly.
    assertTimeoutPreemptively(Duration.ofSeconds(5)) {
      assertThrows(ClassNotFoundException::class.java) {
        a.loadClass("com.example.DefinitelyAbsentClass")
      }
    }
  }

  /**
   * As Paper's `PluginClassLoader` finds a class: in its own parent, then in every loader of the
   * server's global group, each asked for its own classes only.
   */
  private class PaperLikeLoader(parent: ClassLoader) : ClassLoader(parent) {
    val group = mutableListOf<ConfiguredPluginClassLoader>()

    override fun findClass(name: String): Class<*> {
      for (loader in group) {
        try {
          return loader.loadClass(name, false, false, true)
        } catch (_: ClassNotFoundException) {}
      }
      throw ClassNotFoundException(name)
    }
  }

  @TempDir lateinit var classesDir: File

  /** A dev loader in the group of its own parent, as it is once Paper has enabled its plugin. */
  private fun enabledDevLoader(parent: PaperLikeLoader): DevPluginClassLoader =
      DevPluginClassLoader(
              arrayOf(classesDir.toURI().toURL()),
              parent,
              pmReturning { arrayOf(pluginLoadedBy(parent)) },
          )
          .also(parent.group::add)

  @Test
  fun `an absent class is not found when paper knows the loader`() {
    val paper = PaperLikeLoader(javaClass.classLoader)
    enabledDevLoader(paper).use { dev ->
      // From the plugin itself, and from any other plugin: TrainCarts looking for an optional one.
      for (asked in listOf(dev, paper)) {
        assertThrows(ClassNotFoundException::class.java) {
          asked.loadClass("com.example.DefinitelyAbsentClass")
        }
      }
    }
  }

  @Test
  fun `another plugin finds the dev plugin's classes through paper's group`() {
    File(classesDir, "FromDev.class").writeBytes(BytecodeFixtures.emptyClass("FromDev"))
    val paper = PaperLikeLoader(javaClass.classLoader)
    enabledDevLoader(paper).use { dev ->
      val found = paper.loadClass("FromDev")
      assertSame(dev, found.classLoader)
      assertSame(found, dev.loadClass("FromDev"))
    }
  }

  @Test
  fun `a request that is not global is answered with the loader's own classes only`() {
    val paper = PaperLikeLoader(javaClass.classLoader)
    enabledDevLoader(paper).use { dev ->
      // Already seen through the parent, which must not make it one of its own.
      dev.loadClass("java.lang.String")
      assertThrows(ClassNotFoundException::class.java) {
        dev.loadClass("java.lang.String", false, false, true)
      }
      assertSame(String::class.java, dev.loadClass("java.lang.String", false, true, true))
    }
  }
}
