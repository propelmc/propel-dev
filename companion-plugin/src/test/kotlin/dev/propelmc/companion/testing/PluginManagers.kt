@file:Suppress("DEPRECATION") // Bukkit deprecates its own plugin manager, which the probe needs

package dev.propelmc.companion.testing

import io.papermc.paper.plugin.configuration.PluginMeta
import org.bukkit.Server
import org.bukkit.event.HandlerList
import org.bukkit.plugin.Plugin
import org.bukkit.plugin.PluginManager
import org.bukkit.plugin.SimplePluginManager
import org.bukkit.plugin.java.JavaPlugin

/** Has the name and the method of Paper's, which the probe goes by. */
class MetaDependencyTree {
  val added = mutableListOf<String>()

  fun add(plugin: PluginMeta) {
    added += plugin.name
  }
}

/** A server whose plugin manager is a real [SimplePluginManager], which the probe looks into. */
internal class FakeServerWithSpm(
    private val delegate: Server,
    private val spm: SimplePluginManager,
) : Server by delegate {
  override fun getPluginManager(): PluginManager = spm
}

/**
 * Tiny stand-in for Paper's modern plugin manager. SPM delegates `enablePlugin`/`disablePlugin` to
 * whatever lives in `paperPluginManager`. We satisfy that contract by calling
 * `JavaPlugin.setEnabled` directly — that's what real Paper does under the hood, minus the
 * datapack/event plumbing we don't need here.
 *
 * Like real Paper's `PaperPluginInstanceManager`, it keeps its OWN `lookupNames` map and resolves
 * `getPlugin(name)` from it — NOT from SPM's map. This models the empirically-verified 1.21.11
 * behavior that the host's dual-write exists for: an SPM-only registration must make these tests
 * fail the cross-plugin lookup, exactly as it does on a real server.
 */
internal open class MinimalEnableManager(mock: PluginManager) : PluginManager by mock {
  /** Resolved by the probe via generic signature — same shape as Paper's instance manager. */
  val lookupNames: MutableMap<String, Plugin> = mutableMapOf()

  /** What `getPlugins()` returns, found the same way. */
  val plugins: MutableList<Plugin> = mutableListOf()

  /** One level deeper, as Paper has it on its instance manager. */
  val parts = Parts()

  class Parts {
    val dependencyTree = MetaDependencyTree()
  }

  // JavaPlugin.setEnabled internally calls onEnable / onDisable on transition. We only need to
  // flip the flag — Paper's manager would also fire PluginEnable/DisableEvent, but the host
  // tests don't observe events.
  override fun enablePlugin(plugin: Plugin) {
    if (plugin !is JavaPlugin || plugin.isEnabled) return
    try {
      plugin.isEnabled = true
    } catch (_: IllegalStateException) {
      plugin.isEnabled = false // As Paper does: log, and leave the plugin disabled.
    }
  }

  override fun disablePlugin(plugin: Plugin) {
    if (plugin !is JavaPlugin || !plugin.isEnabled) return
    plugin.isEnabled = false
    HandlerList.unregisterAll(plugin)
  }

  override fun getPlugin(name: String): Plugin? = lookupNames[name.lowercase()]

  /**
   * Resolve from our own map, exactly like Paper's instance manager does. This override is load-
   * bearing, not a convenience: `SimplePluginManager.getPlugins()` delegates to whatever sits in
   * `paperPluginManager` — which is this object — so inheriting the `by spm` delegation would
   * bounce the two off each other until the stack overflows.
   */
  override fun getPlugins(): Array<Plugin> =
      (plugins + lookupNames.values).distinct().toTypedArray()

  companion object {
    /** Puts a new one where Paper's [SimplePluginManager] keeps the manager it delegates to. */
    fun plantIn(spm: SimplePluginManager, mock: PluginManager): MinimalEnableManager =
        MinimalEnableManager(mock).also { plantIn(spm, it) }

    fun plantIn(spm: SimplePluginManager, manager: MinimalEnableManager) {
      val field = SimplePluginManager::class.java.getDeclaredField("paperPluginManager")
      field.isAccessible = true
      field.set(spm, manager)
    }
  }
}
