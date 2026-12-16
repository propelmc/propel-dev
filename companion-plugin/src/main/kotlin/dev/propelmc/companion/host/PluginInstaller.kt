@file:Suppress("DEPRECATION") // Bukkit deprecates plugin.yml's own types, which older Papers have

package dev.propelmc.companion.host

import dev.propelmc.companion.CompanionIpc
import dev.propelmc.companion.HostTransferStatus
import dev.propelmc.companion.PropelDevCompanionPlugin
import dev.propelmc.companion.WorldSyncHandler
import dev.propelmc.companion.sync.BundleReader
import dev.propelmc.companion.sync.SyncPaths
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.jar.JarFile
import java.util.logging.Level
import java.util.logging.Logger
import org.bukkit.Server
import org.bukkit.configuration.InvalidConfigurationException
import org.bukkit.configuration.file.YamlConfiguration
import org.bukkit.plugin.Plugin
import org.bukkit.plugin.PluginLoadOrder

/**
 * Makes the project's server of one that started without any of the project's plugins
 * (`installPlugins`): loads the ones it is to run with, and sets the ones aside that wait for their
 * data ([Dependencies]). So one snapshot of a bare server does for every project, and a change of
 * the project's plugins doesn't start Paper again.
 *
 * What fails halfway leaves a server that is no use. The CLI ends it, and has one built that starts
 * with the plugins.
 */
class PluginInstaller(
    private val server: Server,
    private val serverRoot: File,
    private val logger: Logger,
    private val ipc: CompanionIpc,
    private val threads: WorldSyncHandler.Threads,
    private val dependencies: Dependencies,
) {
  private val state = File(serverRoot, PropelDevCompanionPlugin.STATE_DIR)
  private val waitingDirectory = File(state, Dependencies.DIRECTORY)
  private val late = LatePlugins(server, logger)

  /** Unpacks [bundle] on the calling thread, then has the main thread do the rest. */
  fun handle(request: HostInstallPluginsRequest, bundle: InputStream) {
    val start = System.currentTimeMillis()
    val unpacked = File(state, "installing-${System.nanoTime()}")
    answeringFailure(request, start, unpacked) {
      val paths = unpack(bundle, unpacked)
      threads.main {
        answeringFailure(request, start, unpacked) {
          val loaded = install(request, unpacked, paths)
          unpacked.deleteRecursively()
          // A tick later, when what the plugins left to the next one is done as well: a snapshot
          // may follow the answer.
          threads.main { ipc.sendPluginsInstalled(installed(request, start, loaded)) }
        }
      }
    }
  }

  private fun installed(request: HostInstallPluginsRequest, start: Long, loaded: List<String>) =
      HostPluginsInstalled(
          requestId = request.requestId,
          status = HostTransferStatus.OK,
          loaded = loaded,
          dependencies = dependencies.names,
          durationMs = System.currentTimeMillis() - start,
      )

  private fun answeringFailure(
      request: HostInstallPluginsRequest,
      start: Long,
      unpacked: File,
      work: () -> Unit,
  ) {
    val problem =
        try {
          return work()
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) { // Any plugin's own, too.
          e
        } catch (e: LinkageError) {
          e
        }
    logger.log(Level.WARNING, "Could not install the plugins the CLI sent", problem)
    unpacked.deleteRecursively()
    ipc.sendPluginsInstalled(
        HostPluginsInstalled(
            requestId = request.requestId,
            status = HostTransferStatus.FAILED,
            dependencies = dependencies.names,
            durationMs = System.currentTimeMillis() - start,
            message = problem.message ?: problem.javaClass.simpleName,
        )
    )
  }

  private fun unpack(bundle: InputStream, into: File): Set<String> {
    val target =
        object : BundleReader.Target {
          override fun open(path: String): OutputStream {
            if (!hasPlace(path)) throw IOException("no place for \"$path\" in this server")
            val file = SyncPaths.resolve(into, path)
            file.parentFile.mkdirs()
            return file.outputStream()
          }

          override fun deleted(path: String) =
              throw IOException("an installation deletes nothing, but names \"$path\"")
        }
    return BundleReader(bundle).read(target).keys
  }

  /** A jar by its name alone, and of other files only those of a plugin. */
  private fun hasPlace(path: String): Boolean {
    val name = path.substringAfter('/', "")
    return when (path.substringBefore('/')) {
      NOW,
      WAITING -> SyncPaths.isName(name)
      FILES -> isPluginsFile(name)
      else -> false
    }
  }

  /** Whether [path] is below `plugins`, and nothing that Paper would take for a plugin. */
  private fun isPluginsFile(path: String): Boolean {
    val name = path.substringAfter("${SyncPaths.PLUGINS}/", "")
    return path.startsWith("${SyncPaths.PLUGINS}/") &&
        name.isNotEmpty() &&
        !name.startsWith("update/") &&
        !(SyncPaths.isName(name) && name.endsWith(".jar", ignoreCase = true))
  }

  /** Returns the names of the plugins that run now. */
  private fun install(
      request: HostInstallPluginsRequest,
      unpacked: File,
      paths: Set<String>,
  ): List<String> {
    val named = request.loadNow.map { "$NOW/$it" } + request.waiting.map { "$WAITING/${it.jar}" }
    val jars = paths.filterNot { it.startsWith("$FILES/") }
    if (named.toSet() != jars.toSet()) throw IOException("the jars are not the ones announced")
    if (!request.waiting.all { SyncPaths.isName(it.name) }) {
      throw IOException("a plugin's name cannot be one of a directory")
    }
    // The plugins find their files as they are loaded.
    for (path in paths - jars.toSet()) {
      val file = SyncPaths.resolve(serverRoot, path.substringAfter('/'))
      move(File(unpacked, path), file)
    }
    if (request.waiting.isNotEmpty()) {
      for (plugin in request.waiting) {
        move(File(unpacked, "$WAITING/${plugin.jar}"), File(waitingDirectory, plugin.jar))
      }
      dependencies.haveWait(request.waiting)
    }
    return loadNow(request.loadNow.map { File(unpacked, "$NOW/$it") })
  }

  private fun move(from: File, to: File) {
    Files.createDirectories(to.parentFile.toPath())
    Files.move(from.toPath(), to.toPath(), REPLACE_EXISTING)
  }

  private fun loadNow(jars: List<File>): List<String> {
    if (jars.isEmpty()) return emptyList()
    jars.forEach(::haveBukkitTakeIt)
    val plugins = jars.map { jar ->
      val place = File(server.pluginsFolder, jar.name)
      if (place.exists()) throw IOException("there is a '${jar.name}' in this server already")
      move(jar, place)
      load(place)
    }
    // As Paper starts: first those that ask for it, then the others.
    val (early, others) = plugins.partition { it.description.load == PluginLoadOrder.STARTUP }
    val names = (early + others).map { it.name }
    val running = late.enable(names)
    names.firstOrNull { it !in running }?.let { throw IOException("'$it' did not enable") }
    late.announceServerLoad(names)
    return names
  }

  private fun load(jar: File): Plugin =
      try {
        late.load(jar)
      } catch (e: LateLoadException) {
        throw IOException("'${jar.name}' did not load: ${e.message}", e)
      }

  /**
   * Takes the `paper-plugin.yml` out of a [jar] that has a `plugin.yml` beside it. Paper prefers
   * the first, and refuses to load such a plugin once it has started; by the other it is a Bukkit
   * plugin like any. Refuses a jar for which that would leave out a part of its start.
   */
  private fun haveBukkitTakeIt(jar: File) {
    val (bukkitYml, paperYml) =
        JarFile(jar).use { open ->
          listOf(PLUGIN_YML, PAPER_PLUGIN_YML).map { name ->
            open.getJarEntry(name)?.let { entry ->
              open.getInputStream(entry).use { it.reader().readText() }
            }
          }
        }
    if (paperYml == null) return
    val problem =
        if (bukkitYml == null) "is a Paper plugin, which only a starting server loads"
        else bootOnlyPartOf(paperYml)?.let { "has a $it, which only a starting server runs" }
    if (problem != null) throw IOException("'${jar.name}' $problem")
    // The other entries stay as they are, compressed.
    FileSystems.newFileSystem(jar.toPath()).use { Files.delete(it.getPath(PAPER_PLUGIN_YML)) }
  }

  private fun bootOnlyPartOf(paperYml: String): String? =
      try {
        val description = YamlConfiguration().apply { loadFromString(paperYml) }
        BOOT_ONLY.firstOrNull(description::contains)
      } catch (e: InvalidConfigurationException) {
        throw IOException("a $PAPER_PLUGIN_YML cannot be read: ${e.message}", e)
      }

  internal companion object {
    // What is in the bundle. Mirror of the CLI's `InstallPluginsRequest`.
    const val NOW = "now"
    const val WAITING = "waiting"
    const val FILES = "files"

    private val BOOT_ONLY = listOf("bootstrapper", "loader")
  }
}

/** Mirror of the CLI's `InstallPluginsRequest`. */
data class HostInstallPluginsRequest(
    val requestId: String = "",
    /** The jars of the plugins to load right away, each after those it builds on. */
    val loadNow: List<String> = emptyList(),
    /** The plugins that start with the developer's, in their order. */
    val waiting: List<WaitingPlugin> = emptyList(),
)

/** Mirror of the CLI's `PluginsInstalled`, sent as a `pluginsInstalled` message. */
data class HostPluginsInstalled(
    val requestId: String,
    val status: HostTransferStatus,
    /** The plugins that run now. */
    val loaded: List<String> = emptyList(),
    /** Whose data the CLI keeps from here on, as in the `welcome`. */
    val dependencies: List<String> = emptyList(),
    val durationMs: Long = 0,
    val message: String? = null,
)
