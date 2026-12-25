package dev.propelmc.companion.host

import dev.propelmc.companion.AgentAccess
import dev.propelmc.companion.DevPluginClassLoader
import dev.propelmc.companion.PluginInitContext
import io.papermc.paper.plugin.provider.classloader.PaperClassLoaderStorage
import java.io.File
import java.net.URL
import java.util.jar.JarFile
import java.util.logging.Logger
import org.bukkit.Server
import org.bukkit.plugin.Plugin
import org.bukkit.plugin.PluginDescriptionFile
import org.bukkit.plugin.java.JavaPlugin

/**
 * Loads the developer's plugin into the running server, once.
 *
 * Paper itself only loads the companion. The developer's plugin arrives after the VM is restored,
 * and a `load` message on the companion socket makes the host:
 *
 * 1. Load the plugins it may build on, which waited for their data ([Dependencies]), then parse and
 *    validate `plugin.yml` (shapes that cannot load late are refused).
 * 2. Build a [DevPluginClassLoader], a
 *    [io.papermc.paper.plugin.provider.classloader.ConfiguredPluginClassLoader] with cross-plugin
 *    visibility that carries a [PluginInitContext].
 * 3. Instantiate the plugin. Paper's `JavaPlugin` constructor sees the loader and calls back into
 *    its `init(plugin)`, which wires the plugin's state.
 * 4. Register it with the plugin manager, so that another plugin's `getPlugin(name)` works, so that
 *    Paper loads one which depends on it, and so that it is in `getPlugins()` and `/plugins`.
 * 5. Call its `onLoad`, then load the plugins that build on it. Nobody is enabled before, as when
 *    Paper starts: a plugin may take things from others for as long as it is not enabled itself.
 *    Only one with `load: STARTUP` is by now, as it had to be there before the dev world.
 * 6. Enable the plugins it may build on, register its commands and permissions through public API,
 *    and enable it through the plugin manager, so `PluginEnableEvent` fires.
 * 7. Enable the plugins that build on it, and have all of them hear the `ServerLoadEvent` that they
 *    came too late for. One of those that fails is in the server's log, as it is in any server.
 *
 * There is deliberately no unload. A structural change gets a freshly restored VM, so there is
 * nothing to tear down and no old classloader to leak. A second load into the same server is
 * refused, as is one after a build whose code already ran and failed: either would hide the state
 * the first one left behind. A request refused before any plugin code ran leaves the server
 * pristine, and the next one is served.
 */
open class InnerPluginHost(
    private val server: Server,
    private val parentClassLoader: ClassLoader,
    private val probe: ReflectionProbe,
    private val logger: Logger,
    private val dependencies: Dependencies,
    private val recordPackages: (List<String>) -> Unit = AgentAccess::setRecordedPackages,
) {

  companion object {
    /** Rendered by the CLI when a load request points at a Paper plugin (`paper-plugin.yml`). */
    internal const val PAPER_PLUGIN_MESSAGE =
        "This is a Paper plugin (paper-plugin.yml), which cannot be loaded into a running " +
            "server. Use `propel dev --mode native`."
  }

  private val commandRegistrar = CommandRegistrar(server, logger)
  private val permissionRegistrar = PermissionRegistrar(server, logger)
  private val late = LatePlugins(server, logger)

  /** The loaded plugin, set only once it is enabled. */
  private var active: JavaPlugin? = null

  /** The plugin whose code has run in this server, whether or not it then loaded. */
  private var ranPlugin: String? = null

  /** The loaded plugin, or `null` before a successful load and after [shutdown]. */
  open fun current(): JavaPlugin? = active

  /** Serves one load request. Never throws an [Exception]: every failure is a result. */
  open fun handleRequest(request: HostLoadRequest): HostLoadResult {
    val start = System.currentTimeMillis()
    fun elapsed() = System.currentTimeMillis() - start
    return try {
      HostLoadResult.Ok(load(request), elapsed())
    } catch (e: LoadRefusedException) {
      HostLoadResult.Failed(e.message, elapsed(), e.failedDependency)
    } catch (
        @Suppress("TooGenericExceptionCaught") // The plugin's own constructor can throw anything.
        e: Exception) {
      val cause = (e as? ReflectiveOperationException)?.cause ?: e
      logger.severe("Load of '${request.pluginName}' failed: ${cause.stackTraceToString()}")
      HostLoadResult.Failed("${cause.javaClass.simpleName}: ${cause.message}", elapsed())
    } catch (e: LinkageError) {
      logger.severe("Load of '${request.pluginName}' failed: ${e.stackTraceToString()}")
      HostLoadResult.Failed("${e.javaClass.simpleName}: ${e.message}", elapsed())
    }
  }

  /**
   * Disables the loaded plugin, so its `onDisable` runs and saves its state when the server stops.
   * Paper has done so already where the plugin is in its list ([ReflectionProbe.pluginList]).
   * Idempotent.
   */
  open fun shutdown() {
    val plugin = active ?: return
    active = null
    server.pluginManager.disablePlugin(plugin)
  }

  /** Runs the load pipeline and returns the plugin's name. */
  private fun load(request: HostLoadRequest): String {
    ranPlugin?.let { refuse("'$it' already ran in this server; a new build needs a fresh one") }
    val description = readDescription(request)
    dependencies.startBeforeWorld()
    refuseWithoutThoseItNeeds(description)
    when (val verdict = PluginYmlValidator.validate(description, server, logger)) {
      is PluginYmlValidator.Result.Reject -> refuse(verdict.message)
      PluginYmlValidator.Result.Ok -> {}
    }

    val dataFolder = File(server.pluginsFolder, description.name)
    val context = PluginInitContext(server, description, dataFolder, File(request.jarPath))
    val classLoader =
        DevPluginClassLoader(
            classLoaderUrls(request),
            parentClassLoader,
            server.pluginManager,
            context,
        )
    var loaded = false
    letBStatsRun()
    try {
      ranPlugin = description.name
      // Before its first class is defined: a patch is verified against what is recorded from here.
      recordPackages(request.recordedPackages)
      val plugin = instantiate(classLoader, description)
      register(plugin, description, request.jarPath)
      late.callOnLoad(plugin)
      dependencies.loadAfterPlugin()
      dependencies.startBeforePlugin()
      refuseWithoutThoseItNeeds(description)
      permissionRegistrar.register(description)
      commandRegistrar.register(plugin, description)
      server.pluginManager.enablePlugin(plugin)
      // The plugin manager logs what onEnable throws and disables the plugin instead of throwing.
      if (!plugin.isEnabled) {
        refuse("'${description.name}' did not enable; see the server log for its exception")
      }
      dependencies.startAfterPlugin()
      fireLifecycleCommandCollection()
      dependencies.announceServerLoad(plugin)
      active = plugin
      loaded = true
    } finally {
      // Whatever failed, do not leave the plugin's jar open.
      if (!loaded) closeQuietly(classLoader)
    }
    return description.name
  }

  /**
   * bStats refuses to run under the name it was published with. A build gives it another one in the
   * plugin's jar, but here the libraries come as they were published.
   */
  private fun letBStatsRun() {
    if (System.getProperty(BSTATS_CHECK) == null) System.setProperty(BSTATS_CHECK, "false")
  }

  private fun refuseWithoutThoseItNeeds(description: PluginDescriptionFile) {
    val failed = dependencies.failedOf(description.depend) ?: return
    throw LoadRefusedException(
        "'$failed', which it depends on, did not start; see the server log for its exception",
        failed.takeIf { it in dependencies.names },
    )
  }

  private fun instantiate(
      classLoader: DevPluginClassLoader,
      description: PluginDescriptionFile,
  ): JavaPlugin {
    val instance =
        classLoader.loadClass(description.main).getDeclaredConstructor().newInstance()
            as? JavaPlugin ?: refuse("main class '${description.main}' does not extend JavaPlugin")
    // A Paper build whose constructor does not call back into the loader: wire the plugin up here.
    if (classLoader.getPlugin() == null) classLoader.init(instance)
    check(classLoader.getPlugin() === instance) { "plugin was not initialized by its classloader" }
    return instance
  }

  private fun register(plugin: JavaPlugin, description: PluginDescriptionFile, jarPath: String) {
    addToLookupNames(description.name, plugin)
    for (other in description.provides) {
      if (server.pluginManager.getPlugin(other) == null) addToLookupNames(other, plugin)
    }
    // Paper would do this only as it enables the plugin, and others may need its classes before.
    PaperClassLoaderStorage.instance()
        .registerUnsafePlugin(plugin.javaClass.classLoader as DevPluginClassLoader)
    probe.paperDependencies?.add(description)
    probe.pluginList?.add(plugin)
    try {
      probe.pluginListing?.add(description, File(jarPath).toPath())
    } catch (e: ReflectiveOperationException) {
      logger.warning("'${description.name}' runs, but /plugins does not show it: ${e.cause ?: e}")
    }
    if (server.pluginManager.getPlugin(description.name) == null) {
      logger.warning(
          "Other plugins cannot find '${description.name}': getPlugin(name) returns null"
      )
    }
  }

  /**
   * Re-fires Paper's `LifecycleEvents.COMMANDS` collection after the plugin is enabled, so
   * Brigadier commands its `onEnable` registered handlers for exist immediately — Paper otherwise
   * only collects them at startup or `/minecraft:reload` (see [LifecycleCommandSync]). Follows up
   * with [BrigadierSync.sync] because the re-collection itself does not push command-tree packets
   * to clients.
   *
   * This synchronously runs the COMMANDS handlers of all loaded plugins on the main thread. A
   * handler that throws is downgraded to a severe log: the plugin itself is already enabled and
   * working.
   *
   * No-op when the runtime has no Brigadier lifecycle-command machinery
   * ([ReflectionProbe.lifecycleCommandSync] is null). Protected-open so orchestration tests can
   * record invocations.
   */
  protected open fun fireLifecycleCommandCollection() {
    val sync = probe.lifecycleCommandSync ?: return
    try {
      sync.fire()
      BrigadierSync.sync(server)
    } catch (
        @Suppress("TooGenericExceptionCaught") // Handler exceptions must not fail the load.
        e: Exception) {
      val cause = (e as? java.lang.reflect.InvocationTargetException)?.targetException ?: e
      logger.severe("Brigadier command re-collection failed: $cause")
    }
  }

  private fun addToLookupNames(name: String, plugin: JavaPlugin) {
    val key = name.lowercase()
    // Paper's modern manager consults its own map for getPlugin(name), and the SimplePluginManager
    // write below is invisible to it. Write both: the first for lookups, the second for plugins
    // that still read it reflectively.
    probe.paperLookupNames?.put(key, plugin)
    val spm = ReflectionProbe.unwrapSpm(server.pluginManager) ?: return
    @Suppress("UNCHECKED_CAST")
    val map = probe.spmLookupNamesField.get(spm) as MutableMap<String, Plugin>
    map[key] = plugin
  }

  private fun closeQuietly(classLoader: DevPluginClassLoader) {
    try {
      classLoader.close()
    } catch (e: java.io.IOException) {
      logger.warning("Failed to close the plugin's classloader: ${e.message}")
    }
  }

  // ── plugin.yml resolution ───────────────────────────────────────────

  /** Reads `plugin.yml` from the resources directory, else from the jar. */
  private fun readDescription(request: HostLoadRequest): PluginDescriptionFile {
    val fromDirectory = File(request.resourcesDir, PLUGIN_YML)
    if (request.resourcesDir.isNotEmpty() && fromDirectory.isFile) {
      return fromDirectory.inputStream().use(::PluginDescriptionFile)
    }
    val jar = File(request.jarPath)
    val paperPluginInResources =
        request.resourcesDir.isNotEmpty() && File(request.resourcesDir, PAPER_PLUGIN_YML).isFile
    if (!jar.isFile) refuse(missingDescriptor(paperPluginInResources))
    return JarFile(jar).use { jarFile ->
      val entry =
          jarFile.getJarEntry(PLUGIN_YML)
              ?: refuse(
                  missingDescriptor(
                      paperPluginInResources || jarFile.getJarEntry(PAPER_PLUGIN_YML) != null
                  )
              )
      jarFile.getInputStream(entry).use(::PluginDescriptionFile)
    }
  }

  private fun missingDescriptor(isPaperPlugin: Boolean): String =
      if (isPaperPlugin) PAPER_PLUGIN_MESSAGE else "plugin.yml not found"

  /** The build's directories and dependencies, or just the jar when the request names none. */
  private fun classLoaderUrls(request: HostLoadRequest): Array<URL> =
      (request.classesDirs + request.resourcesDir + request.runtimeClasspath)
          .filter { it.isNotEmpty() }
          .ifEmpty { listOf(request.jarPath) }
          .map { File(it).toURI().toURL() }
          .toTypedArray()
}

internal const val PLUGIN_YML = "plugin.yml"
internal const val PAPER_PLUGIN_YML = "paper-plugin.yml"
internal const val BSTATS_CHECK = "bstats.relocatecheck"

/** A load the host turns down with a message meant for the developer, not a stack trace. */
private class LoadRefusedException(
    override val message: String,
    val failedDependency: String? = null,
) : Exception(message)

private fun refuse(message: String): Nothing = throw LoadRefusedException(message)
