@file:Suppress("DEPRECATION") // SimplePluginManager is deprecated, and what Paper still runs on

package dev.propelmc.companion.host

import dev.propelmc.companion.DevPluginClassLoader
import io.papermc.paper.plugin.configuration.PluginMeta
import java.io.File
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.lang.reflect.ParameterizedType
import org.bukkit.Server
import org.bukkit.plugin.Plugin
import org.bukkit.plugin.PluginDescriptionFile
import org.bukkit.plugin.PluginManager
import org.bukkit.plugin.SimplePluginManager
import org.bukkit.plugin.java.JavaPlugin

/**
 * Resolves and caches every reflection point the host needs, and verifies the runtime supports the
 * plugin-loader API that dev-mode loading is built on.
 *
 * Run once at first host use. If any required guard fails, throw [UnsupportedPaperVersionException]
 * and refuse to load — better a clear, actionable error than partial functionality.
 *
 * **The host's entire reflection footprint lives here.** One set of compatibility guards and the
 * points the host writes through:
 *
 * 1. **ConfiguredPluginClassLoader integration guard** — dev-mode loading relies on Paper's
 *    `JavaPlugin` no-arg ctor calling back into a `ConfiguredPluginClassLoader` (implemented by
 *    [DevPluginClassLoader]) to initialize the plugin. Paper has all of that from 1.19.4 on. The
 *    guard confirms the interface, the `PluginMeta` type, the 7-arg `JavaPlugin.init` the loader
 *    invokes, and that [DevPluginClassLoader] concretely implements every interface method (so a
 *    future Paper adding a method surfaces as a clear probe failure, not an AbstractMethodError at
 *    load time).
 *
 * 2. **The plugin lookup maps** — `Map<String, Plugin>` consulted by `getPlugin(name)`, so that
 *    other plugins find the host-loaded one.
 *
 * The rest is optional: [pluginList], [pluginListing], [paperDependencies] and
 * [lifecycleCommandSync].
 */
class ReflectionProbe
private constructor(
    val spmLookupNamesField: Field,
    /**
     * The lookup map Paper's modern plugin manager ACTUALLY consults for `getPlugin(name)`, or
     * `null` when no Paper manager is present (unit tests, legacy runtimes) and SPM's own map is
     * authoritative. Verified empirically on Paper 1.21.11: writing only SPM's `lookupNames` leaves
     * cross-plugin `getPlugin(name)` returning null, because `PaperPluginManagerImpl`'s instance
     * manager keeps its own map.
     */
    val paperLookupNames: MutableMap<String, Plugin>?,
    /**
     * What `getPlugins()` returns, and what the server disables when it stops: Paper's own list, or
     * SPM's where that is authoritative. `null` where it is not to be found, and the plugin is then
     * only missing from that.
     */
    val pluginList: MutableList<Plugin>?,
    /** What `/plugins` shows, or `null` where Paper has no such list. */
    val pluginListing: PaperPluginListing?,
    /**
     * What Paper knows of who depends on whom, or `null` where it keeps no such record, or keeps it
     * in another way. A plugin that is not in there is missing to those with a `depend` on it,
     * which Paper then refuses to load, and those with a `softdepend` do not see its classes.
     */
    val paperDependencies: PaperDependencyTree?,
    /**
     * Fires Paper's `LifecycleEvents.COMMANDS` re-collection the way `/minecraft:reload` does, or
     * `null` when this runtime has no Brigadier lifecycle-command machinery to drive (pre-1.20.6
     * Paper, unit-test fakes). Null is NOT an error: plugins that don't use lifecycle commands are
     * completely unaffected, and on runtimes without the API there is nothing to re-collect. A
     * runtime that HAS the API but whose internals don't match what we resolve is an error — see
     * [resolveLifecycleCommandSync].
     */
    val lifecycleCommandSync: LifecycleCommandSync?,
) {

  companion object {
    private const val CPCL_INTERFACE =
        "io.papermc.paper.plugin.provider.classloader.ConfiguredPluginClassLoader"
    private const val PLUGIN_META = "io.papermc.paper.plugin.configuration.PluginMeta"

    // Brigadier lifecycle-command re-collection touchpoints. The first two are paper-api types;
    // the runner and registrar are paper-server internals (verified via javap on the shipped
    // 1.21.4 and 1.21.11 server jars — identical shapes).
    private const val LIFECYCLE_EVENTS =
        "io.papermc.paper.plugin.lifecycle.event.types.LifecycleEvents"
    private const val RELOADABLE_CAUSE =
        "io.papermc.paper.plugin.lifecycle.event.registrar.ReloadableRegistrarEvent\$Cause"
    private const val LIFECYCLE_RUNNER =
        "io.papermc.paper.plugin.lifecycle.event.LifecycleEventRunner"
    private const val PAPER_COMMANDS = "io.papermc.paper.command.brigadier.PaperCommands"

    private const val REGISTRAR_EVENT_ARITY = 4

    private const val VERSION_FLOOR_MESSAGE =
        "This Paper version predates the plugin-loader API (needs Paper 1.19.4+). Use " +
            "`propel dev --mode native`."

    /**
     * Resolves all reflection targets and runs the compatibility guards. Throws
     * [UnsupportedPaperVersionException] if the host cannot proceed.
     */
    fun probe(server: Server): ReflectionProbe {
      val errors = mutableListOf<String>()

      // CPCL guard runs FIRST — nothing may touch DevPluginClassLoader::class.java until (a) below
      // confirms the interface exists on this runtime.
      runCpclGuard(errors)

      val lookupField =
          resolveSpmLookupNamesField(server)
              ?: run {
                errors.add(
                    "SimplePluginManager.lookupNames field not found. " +
                        "Host cannot register the inner plugin for cross-plugin name lookups."
                )
                null
              }

      val paperLookupNames = resolvePaperLookupNames(server, errors)
      val paperDependencies = resolvePaperDependencies(server)

      val lifecycleCommandSync = resolveLifecycleCommandSync(server, errors)

      if (errors.isNotEmpty() || lookupField == null) {
        throw UnsupportedPaperVersionException(buildMessage(server, errors))
      }

      return ReflectionProbe(
          lookupField,
          paperLookupNames,
          resolvePluginList(server),
          PaperPluginListing.of(server.javaClass.classLoader),
          paperDependencies,
          lifecycleCommandSync,
      )
    }

    /**
     * Resolves the internals behind Paper's `/minecraft:reload` lifecycle-command re-collection:
     * `LifecycleEventRunner.INSTANCE.callReloadableRegistrarEvent(...)` plus
     * `PaperCommands.INSTANCE.setValid()` (both `paper-server` classes), and the API-side
     * `LifecycleEvents.COMMANDS` event type and `ReloadableRegistrarEvent.Cause.RELOAD` arguments.
     *
     * Returns `null` without error when the runtime has no Brigadier lifecycle-command API at all:
     * no `LifecycleEvents` class or no `COMMANDS` field (Paper < 1.20.6 — older than the API), or
     * no `syncCommands` method on the server class (not a CraftServer — unit-test fakes). In both
     * cases there is nothing to re-collect and plugins without lifecycle commands are unaffected.
     *
     * Once the runtime demonstrably HAS the API (`COMMANDS` resolvable AND a CraftServer-shaped
     * server), every internal must resolve — a failure means Paper moved the re-collection
     * machinery, and silently skipping it would make dev-loaded plugins' Brigadier commands never
     * register. That is a correctness hole, so it is a probe error, not a degraded mode.
     */
    internal fun resolveLifecycleCommandSync(
        server: Server,
        errors: MutableList<String>,
    ): LifecycleCommandSync? {
      val apiLoader = JavaPlugin::class.java.classLoader
      val commandsEventType =
          try {
            Class.forName(LIFECYCLE_EVENTS, false, apiLoader).getField("COMMANDS").get(null)
          } catch (_: ReflectiveOperationException) {
            null // The API predates lifecycle commands — nothing to re-collect.
          } catch (_: LinkageError) {
            null
          }
      // Without syncCommands it is a unit-test fake — no server-side machinery to drive.
      val isCraftServer = server.javaClass.methods.any { it.name == "syncCommands" }
      if (commandsEventType == null || !isCraftServer) return null

      return try {
        buildLifecycleCommandSync(commandsEventType, apiLoader, server.javaClass.classLoader)
      } catch (e: InternalsChangedException) {
        errors.add(
            "Paper's Brigadier lifecycle-command internals changed: ${e.message}. Host cannot " +
                "re-fire LifecycleEvents.COMMANDS, so dev-loaded plugins' Brigadier commands " +
                "would never register."
        )
        null
      }
    }

    private class InternalsChangedException(message: String, cause: Throwable? = null) :
        Exception(message, cause)

    private fun internalsChanged(what: String, cause: Throwable? = null): Nothing =
        throw InternalsChangedException(what, cause)

    private fun buildLifecycleCommandSync(
        commandsEventType: Any,
        apiLoader: ClassLoader,
        serverLoader: ClassLoader,
    ): LifecycleCommandSync {
      val runner = staticField(LIFECYCLE_RUNNER, "INSTANCE", serverLoader)
      val callMethods =
          runner.javaClass.methods.filter {
            it.name == "callReloadableRegistrarEvent" && it.parameterCount == REGISTRAR_EVENT_ARITY
          }
      val callMethod =
          callMethods.singleOrNull()
              ?: internalsChanged(
                  "expected exactly one $REGISTRAR_EVENT_ARITY-arg " +
                      "LifecycleEventRunner.callReloadableRegistrarEvent, " +
                      "found ${callMethods.size}"
              )
      val paperCommands = staticField(PAPER_COMMANDS, "INSTANCE", serverLoader)
      val setValid =
          try {
            paperCommands.javaClass.getMethod("setValid")
          } catch (e: NoSuchMethodException) {
            internalsChanged("$PAPER_COMMANDS.setValid() not found", e)
          }
      val reloadCause = staticField(RELOADABLE_CAUSE, "RELOAD", apiLoader)

      // Pin that the resolved method actually accepts the arguments we will pass — a signature
      // drift must surface here as a clear probe error, not as an IllegalArgumentException later.
      val args = listOf(commandsEventType, paperCommands, Plugin::class.java, reloadCause)
      for ((param, arg) in callMethod.parameterTypes.zip(args)) {
        if (!param.isInstance(arg)) {
          internalsChanged(
              "callReloadableRegistrarEvent parameter ${param.name} does not accept " +
                  arg.javaClass.name
          )
        }
      }
      return LifecycleCommandSync(
          runner,
          callMethod,
          paperCommands,
          setValid,
          commandsEventType,
          reloadCause,
      )
    }

    /** A public static field's value; both a missing one and a null one mean Paper changed. */
    private fun staticField(className: String, field: String, loader: ClassLoader): Any =
        try {
          Class.forName(className, false, loader).getField(field).get(null)
        } catch (e: ReflectiveOperationException) {
          internalsChanged("$className.$field not found", e)
        } catch (e: LinkageError) {
          internalsChanged("$className.$field not found", e)
        } ?: internalsChanged("$className.$field is null")

    /**
     * Locates the lookup map Paper's modern plugin manager consults for `getPlugin(name)`.
     *
     * On modern Paper, `SimplePluginManager` delegates to the object in its `paperPluginManager`
     * field (`PaperPluginManagerImpl`), whose instance manager keeps its OWN `lookupNames` map —
     * writes to SPM's map are invisible to `getPlugin(name)`. The map is resolved by generic
     * signature (`Map<String, Plugin>`), first on the Paper manager itself, then one field level
     * deeper (it lives on `PaperPluginInstanceManager` on 1.21.x).
     *
     * Returns `null` without error when no Paper manager exists (unit tests, legacy runtimes) —
     * SPM's map is authoritative there. Adds an error when a Paper manager IS present but its map
     * can't be found: that means Paper's internals changed and silent SPM-only registration would
     * break cross-plugin lookups.
     */
    internal fun resolvePaperLookupNames(
        server: Server,
        errors: MutableList<String>,
    ): MutableMap<String, Plugin>? {
      // Without an SPM the probe fails hard on the lookupNames point anyway — nothing to resolve.
      val paperManager = paperManagerOf(server) ?: return null
      val map = withParts(paperManager).firstNotNullOfOrNull { findStringPluginMap(it) }
      if (map == null) {
        errors.add(
            "Paper's plugin manager (${paperManager.javaClass.name}) exposes no " +
                "Map<String, Plugin> lookup field. Host cannot register the inner plugin for " +
                "cross-plugin getPlugin(name)."
        )
      }
      return map
    }

    /** Resolved like the lookup map, by its generic signature: a `List<Plugin>`. */
    private fun resolvePluginList(server: Server): MutableList<Plugin>? {
      val manager = paperManagerOf(server) ?: unwrapSpm(server.pluginManager) ?: return null
      return withParts(manager).firstNotNullOfOrNull { owner ->
        val field = fieldsOf(owner).firstOrNull(::isPluginList)
        @Suppress("UNCHECKED_CAST")
        if (field?.trySetAccessible() == true) field.get(owner) as? MutableList<Plugin> else null
      }
    }

    private fun isPluginList(field: Field): Boolean {
      val type = field.genericType as? ParameterizedType ?: return false
      return List::class.java.isAssignableFrom(field.type) &&
          type.actualTypeArguments.contentEquals(arrayOf(Plugin::class.java))
    }

    /** The one that does the work of [server]'s, or null without one. */
    internal fun paperManagerOf(server: Server): PluginManager? =
        unwrapSpm(server.pluginManager)?.let {
          field(SimplePluginManager::class.java, "paperPluginManager")?.get(it) as? PluginManager
        }

    /**
     * [paperManager], and what is one level deeper: PaperPluginManagerImpl keeps its state on its
     * instance manager. Skips any SimplePluginManager reference — finding SPM's own map there would
     * silently restore the exact bug [resolvePaperLookupNames] exists to fix.
     */
    private fun withParts(paperManager: Any): Sequence<Any> =
        sequenceOf(paperManager) + fieldValues(paperManager).filterNot { it is SimplePluginManager }

    /**
     * `PaperPluginInstanceManager.dependencyTree`, a `MetaDependencyTree`. The same in 1.21.11 and
     * 26.3.
     */
    private fun resolvePaperDependencies(server: Server): PaperDependencyTree? {
      val paperManager = paperManagerOf(server) ?: return null
      return withParts(paperManager)
          .filterNot { it is Plugin || it is Server }
          .flatMap(::fieldValues)
          .firstNotNullOfOrNull(PaperDependencyTree::of)
    }

    /** Every non-null object a field of [owner] refers to; an inaccessible field is skipped. */
    private fun fieldValues(owner: Any): Sequence<Any> =
        fieldsOf(owner)
            .filterNot { it.type.isPrimitive }
            .mapNotNull { field -> if (field.trySetAccessible()) field.get(owner) else null }

    /** Finds the first `Map<String, Plugin>`-typed field on [owner] by generic signature. */
    private fun findStringPluginMap(owner: Any): MutableMap<String, Plugin>? {
      val field = fieldsOf(owner).firstOrNull { isStringPluginMap(it) } ?: return null
      field.isAccessible = true
      @Suppress("UNCHECKED_CAST")
      return field.get(owner) as? MutableMap<String, Plugin>
    }

    private fun isStringPluginMap(field: Field): Boolean {
      val type = field.genericType as? ParameterizedType ?: return false
      return Map::class.java.isAssignableFrom(field.type) &&
          type.actualTypeArguments.contentEquals(arrayOf(String::class.java, Plugin::class.java))
    }

    /**
     * Verifies the ConfiguredPluginClassLoader integration this host is built on. Steps are
     * ordered: (a) the interface, (b) the PluginMeta type, (c) the 7-arg `JavaPlugin.init` the
     * loader calls, (d) that [DevPluginClassLoader] concretely implements every interface method.
     * Steps (c)/(d) only run once (a)/(b) resolve, so [DevPluginClassLoader] is never touched on a
     * pre-1.19.3 runtime where loading it would `NoClassDefFoundError`.
     */
    private fun runCpclGuard(errors: MutableList<String>) {
      val loader = JavaPlugin::class.java.classLoader

      // (a) The ConfiguredPluginClassLoader interface itself. Catch Throwable — a missing
      // transitive type surfaces as NoClassDefFoundError, not ClassNotFoundException.
      val cpclInterface =
          try {
            Class.forName(CPCL_INTERFACE, false, loader)
          } catch (@Suppress("TooGenericExceptionCaught") _: Throwable) {
            errors.add(VERSION_FLOOR_MESSAGE)
            return
          }

      // (b) The PluginMeta type the 7-arg init consumes.
      val metaClass =
          try {
            Class.forName(PLUGIN_META, false, loader)
          } catch (@Suppress("TooGenericExceptionCaught") _: Throwable) {
            errors.add(VERSION_FLOOR_MESSAGE)
            return
          }

      // (c) The exact JavaPlugin.init(...) overload the loader's init(plugin) invokes.
      try {
        JavaPlugin::class
            .java
            .getMethod(
                "init",
                Server::class.java,
                PluginDescriptionFile::class.java,
                File::class.java,
                File::class.java,
                ClassLoader::class.java,
                metaClass,
                java.util.logging.Logger::class.java,
            )
      } catch (_: NoSuchMethodException) {
        errors.add(
            "JavaPlugin.init(Server, PluginDescriptionFile, File, File, ClassLoader, PluginMeta, " +
                "Logger) not found — the plugin-loader init contract changed. $VERSION_FLOOR_MESSAGE"
        )
        return
      }

      // (d) DevPluginClassLoader must concretely implement every method of the runtime interface.
      // Guards against a future Paper adding an interface method we don't override (which would
      // otherwise throw AbstractMethodError at load time — this turns it into a clear probe error).
      for (m in cpclInterface.methods) {
        val impl =
            try {
              @Suppress("SpreadOperator") // getMethod's own signature
              DevPluginClassLoader::class.java.getMethod(m.name, *m.parameterTypes)
            } catch (_: NoSuchMethodException) {
              null
            }
        if (impl == null || Modifier.isAbstract(impl.modifiers)) {
          errors.add(
              "DevPluginClassLoader does not implement ConfiguredPluginClassLoader.${m.name}(...) " +
                  "— the plugin-loader interface gained a method Propel Dev must override."
          )
        }
      }
    }

    private fun resolveSpmLookupNamesField(server: Server): Field? {
      val spm = unwrapSpm(server.pluginManager) ?: return null
      return field(spm.javaClass, "lookupNames")
    }

    /**
     * Modern Paper wraps `SimplePluginManager` inside `PaperPluginManagerImpl`. The wrapper
     * delegates name lookups to SPM, so SPM is the canonical write target. Walk one level of fields
     * to find the nested SPM if the manager isn't already SPM.
     */
    internal fun unwrapSpm(pm: PluginManager): SimplePluginManager? =
        pm as? SimplePluginManager
            ?: fieldValues(pm).filterIsInstance<SimplePluginManager>().firstOrNull()

    private fun field(owner: Class<*>, name: String): Field? =
        try {
          owner.getDeclaredField(name).apply { isAccessible = true }
        } catch (_: NoSuchFieldException) {
          null
        }

    private fun buildMessage(server: Server, errors: List<String>): String {
      val paperVersion =
          try {
            server.javaClass.`package`?.implementationVersion ?: "unknown"
          } catch (
              @Suppress("TooGenericExceptionCaught") // Server may not be initialized yet.
              _: Exception) {
            "unknown"
          }
      return buildString {
        appendLine(
            "Propel Dev cannot load plugins into this Paper version ($paperVersion). " +
                "Use `propel dev --mode native` until Propel Dev is updated."
        )
        appendLine()
        appendLine("Probe failures:")
        for (e in errors) appendLine("  - $e")
      }
    }
  }
}

class UnsupportedPaperVersionException(message: String) : RuntimeException(message)

/** Paper's own record of who depends on whom, which it looks into as it loads a plugin. */
class PaperDependencyTree private constructor(private val tree: Any, private val method: Method) {
  fun add(plugin: PluginMeta) {
    method.invoke(tree, plugin)
  }

  internal companion object {
    private const val CLASS_NAME = "MetaDependencyTree"

    /** Null when [candidate] is something else. */
    fun of(candidate: Any): PaperDependencyTree? {
      val type = classesOf(candidate).firstOrNull { it.simpleName == CLASS_NAME } ?: return null
      val method =
          try {
            type.getMethod("add", PluginMeta::class.java)
          } catch (_: NoSuchMethodException) {
            return null
          }
      return if (method.trySetAccessible()) PaperDependencyTree(candidate, method) else null
    }
  }
}

/** The fields of [owner], whatever class of its own declares them. */
internal fun fieldsOf(owner: Any): Sequence<Field> =
    classesOf(owner).flatMap { it.declaredFields.asSequence() }

/** The class of [any], and all that it extends. */
private fun classesOf(any: Any): Sequence<Class<*>> =
    generateSequence<Class<*>>(any.javaClass) { it.superclass }
