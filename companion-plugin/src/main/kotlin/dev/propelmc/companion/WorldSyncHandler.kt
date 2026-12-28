package dev.propelmc.companion

import com.google.gson.annotations.SerializedName
import dev.propelmc.companion.host.Dependencies
import dev.propelmc.companion.sync.BundleWriter
import dev.propelmc.companion.sync.FileStamp
import dev.propelmc.companion.sync.Operators
import dev.propelmc.companion.sync.PlayerLists
import dev.propelmc.companion.sync.SyncPaths
import dev.propelmc.companion.sync.messageOf
import dev.propelmc.companion.sync.stampOf
import dev.propelmc.companion.sync.unpackBundle
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.util.logging.Level
import java.util.logging.Logger
import org.bukkit.Server
import org.bukkit.World

/**
 * Takes the project's state into this server (`pushFiles`) and gives it back (`pullDelta`). The
 * files themselves belong to the CLI; what is here lasts as long as the server.
 *
 * The work is split by thread. A bundle is unpacked, and a delta sent, off the main thread, since
 * both wait for the network. What touches the server runs on it: saving, comparing, and putting
 * files in place, so that nothing writes a file while it is read or replaced.
 */
class WorldSyncHandler(
    private val server: Server,
    private val serverRoot: File,
    private val logger: Logger,
    private val ipc: CompanionIpc,
    private val threads: Threads,
    private val others: OtherDimensions,
    private val dependencies: Dependencies,
    private val unkept: UnkeptData,
) {
  /** Both run a task later, on the thread they are named after. */
  class Threads(val main: (() -> Unit) -> Unit, val background: (() -> Unit) -> Unit)

  private val state = File(serverRoot, PropelDevCompanionPlugin.STATE_DIR)
  private val operators = Operators(server)
  private val saver = WorldSaver(server)
  private val stop = ServerStop(server, logger)
  private val files = ServerFiles(server, serverRoot, others)
  private val lists = PlayerLists(server, serverRoot, logger)
  private val layout: WorldLayout
    get() = WorldLayout.of(server, serverRoot)

  /** The `level.dat` that came with the dev world, where that is a file of its own. */
  private val keptLevelDat = LevelDat.keptIn(serverRoot)

  /**
   * The roots whose files here go on from the CLI's: a push has filled them, or a pull has already
   * given them back. Only there does a file that is missing mean that it was deleted: in a server
   * that never got the world, all of them are. Main thread only.
   */
  private val shared = mutableSetOf<String>()

  // ── Push ────────────────────────────────────────────────────────────

  private class Unpacked(val directory: File, val files: Map<String, FileStamp>)

  /** Unpacks [bundle] on the calling thread, then has the main thread put it in place. */
  fun handlePush(request: HostPushFilesRequest, bundle: InputStream) {
    val start = System.currentTimeMillis()
    val directory = File(state, "incoming-${System.nanoTime()}")
    answeringFailure(request, start, directory) {
      val unpacked = unpack(request, directory, bundle)
      threads.main {
        answeringFailure(request, start, directory) {
          place(request, unpacked)
          directory.deleteRecursively()
          ipc.sendFilesPushed(
              HostFilesPushed(
                  requestId = request.requestId,
                  status = HostTransferStatus.OK,
                  files = unpacked.files.size,
                  bytes = unpacked.files.values.sumOf { it.size },
                  durationMs = System.currentTimeMillis() - start,
              )
          )
        }
      }
    }
  }

  private fun answeringFailure(
      request: HostPushFilesRequest,
      start: Long,
      directory: File,
      work: () -> Unit,
  ) {
    try {
      work()
    } catch (@Suppress("TooGenericExceptionCaught") e: Exception) { // The CLI waits for an answer.
      logger.log(Level.WARNING, "Could not take the files the CLI sent", e)
      directory.deleteRecursively()
      ipc.sendFilesPushed(
          HostFilesPushed(
              requestId = request.requestId,
              status = HostTransferStatus.FAILED,
              durationMs = System.currentTimeMillis() - start,
              message = messageOf(e),
          )
      )
    }
  }

  private fun unpack(
      request: HostPushFilesRequest,
      directory: File,
      bundle: InputStream,
  ): Unpacked {
    val files = unpackBundle(bundle, directory) { rootOf(it, request.pluginName) }
    return Unpacked(directory, files)
  }

  /** The root that [path] is in. Refuses a file that belongs to nothing the CLI may send. */
  private fun rootOf(path: String, pluginName: String): String {
    val root = SyncPaths.rootOf(path)
    val allowed =
        when (root.substringBefore('/')) {
          SyncPaths.WORLD,
          SyncPaths.NETHER,
          SyncPaths.THE_END,
          SyncPaths.BUILD -> '/' in path
          SyncPaths.PLAYERS ->
              path.split('/').let { it.size > 2 && it[1] in WorldLayout.PLAYER_FILES }
          SyncPaths.PLUGINS ->
              path.startsWith("$root/") &&
                  root.substringAfter('/').let { it == pluginName || it in dependencies.names }
          SyncPaths.SERVER,
          SyncPaths.DIMENSIONS -> files.mayBe(root)
          else -> path == SyncPaths.OPS || path == SyncPaths.LEVEL_DAT
        }
    if (!allowed) throw IOException("no place for \"$path\" in this server")
    return root
  }

  private fun place(request: HostPushFilesRequest, unpacked: Unpacked) {
    files.filesCome(request.worldName)
    val roots = unpacked.files.keys.mapTo(sortedSetOf()) { rootOf(it, request.pluginName) }
    // Everything that can refuse comes first, so that a refusal has changed nothing.
    val world = if (SyncPaths.WORLD in roots) placeForWorld(request.worldName, unpacked) else null
    val dimensions = OtherDimensions.ROOTS.keys.filter { it in roots }
    if (!layout.isModern) dimensions.forEach { requireLegacy(it, unpacked) }
    val players = if (SyncPaths.PLAYERS in roots) layout.players else emptyMap()
    val data = roots.filter { it.startsWith("${SyncPaths.PLUGINS}/") }
    data.forEach { requireWaiting(it.substringAfter('/')) }
    if (SyncPaths.OPS in roots) {
      operators.replaceWith(File(unpacked.directory, SyncPaths.OPS).readText())
    }
    if (world != null) placeWorld(request.worldName, unpacked.directory, world, dimensions)
    // Also without the world: the nether and the end go by it, and so does the next pull.
    if (SyncPaths.LEVEL_DAT in roots) {
      move(File(unpacked.directory, SyncPaths.LEVEL_DAT), keptLevelDat)
    }
    dimensions.forEach { placeDimension(it, File(unpacked.directory, it)) }
    for ((name, place) in players) {
      move(File(unpacked.directory, "${SyncPaths.PLAYERS}/$name"), place)
    }
    data.forEach {
      val place = File(serverRoot, it)
      keepDownloads(place, File(unpacked.directory, it))
      move(File(unpacked.directory, it), place)
    }
    if (SyncPaths.BUILD in roots) {
      move(File(unpacked.directory, SyncPaths.BUILD), File(state, SyncPaths.BUILD))
    }
    shared += roots - placeServerFiles(roots.filter(files::mayBe), unpacked.directory)
  }

  /** Puts those of [roots] in place that the snapshot has none of, and answers the others. */
  private fun placeServerFiles(roots: List<String>, from: File): Set<String> {
    val (ours, snapshots) = roots.partition(files::isProjects)
    ours.forEach { move(File(from, it), files.placeOf(it)) }
    if (ours.any(ServerFiles.LISTS::contains)) lists.read()
    return snapshots.toSet()
  }

  /**
   * What a plugin has here and [sent] has not is kept: it may have downloaded that as the snapshot
   * was made. Another version of it needs other files than the last server's had, and has no
   * network to get them.
   *
   * But no [settings and databases][STATE]. Where a new version has another place for them, it
   * takes over the old ones only as long as there are no new ones.
   */
  private fun keepDownloads(place: File, sent: File) {
    if (!place.isDirectory) return
    val downloads =
        Files.walk(place.toPath()).use { files ->
          files.filter { Files.isRegularFile(it) && !STATE.matches("${it.fileName}") }.toList()
        }
    for (file in downloads) {
      val kept = sent.toPath().resolve(place.toPath().relativize(file))
      if (Files.exists(kept)) continue
      Files.createDirectories(kept.parent)
      Files.move(file, kept)
    }
  }

  private fun placeWorld(name: String, files: File, place: File, dimensions: List<String>) {
    layout.candidates(name).forEach(::delete)
    // It was another world's.
    delete(keptLevelDat)
    dimensions.forEach { completeDimension(files, it) }
    move(File(files, SyncPaths.WORLD), place)
  }

  private fun placeForWorld(name: String, unpacked: Unpacked): File {
    SyncPaths.requireSafe(name)
    val levelDat = "${SyncPaths.WORLD}/${WorldLayout.LEVEL_DAT}" in unpacked.files
    val target =
        layout.placeFor(name, levelDat)
            ?: throw IOException(
                "the world '$name' has no level.dat: it was last played on Minecraft 26 or later, " +
                    "and this server cannot read it"
            )
    val occupied =
        layout.candidates(name).map { it.absoluteFile.normalize() }.toSet() +
            target.absoluteFile.normalize()
    val collidesWithLoaded =
        server.worlds.any { it.name == name || it.worldFolder.absoluteFile.normalize() in occupied }
    if (collidesWithLoaded) {
      throw IOException("the world '$name' is loaded; its files can only go into a fresh server")
    }
    return target
  }

  /** A plugin that runs has read its files, and would write over new ones. */
  private fun requireWaiting(plugin: String) {
    if (plugin !in dependencies.names || !dependencies.haveStarted) return
    throw IOException("'$plugin' runs already; its files can only go into a fresh server")
  }

  private fun requireLegacy(dimension: String, unpacked: Unpacked) {
    val isLegacy =
        "$dimension/${WorldLayout.LEVEL_DAT}" in unpacked.files ||
            unpacked.files.keys.any {
              it.startsWith("$dimension/${LEGACY_DIMENSIONS.getValue(dimension)}/")
            }
    if (isLegacy) return
    throw IOException(
        "the nether and the end were last played on Minecraft 26 or later, and this server cannot " +
            "read them"
    )
  }

  /**
   * Up to 1.21, Minecraft itself has the nether and the end in the level, and only Bukkit has them
   * beside it, with a `level.dat` of their own. A level that has not been in a dev server has none
   * for them, and they get a copy of the level's, as Paper does it when it moves them out.
   */
  private fun completeDimension(directory: File, root: String) {
    val levelDat = File(directory, "${SyncPaths.WORLD}/${WorldLayout.LEVEL_DAT}")
    val its = File(directory, "$root/${WorldLayout.LEVEL_DAT}")
    if (levelDat.isFile && !its.exists()) levelDat.copyTo(its)
  }

  private fun placeDimension(root: String, files: File) {
    if (others.find(root) == null) {
      logger.warning("This server runs without '$root'. Its files stay with the CLI")
      return
    }
    if (layout.isModern && File(files, WorldLayout.LEVEL_DAT).isFile) {
      // From a server up to 1.21. Where worlds were then, this one finds it and converts it.
      others.replace(root) { place ->
        delete(place)
        layout.candidates(others.nameOf(root)).forEach(::delete)
        move(files, File(serverRoot, others.nameOf(root)))
      }
    } else
        others.replace(root) { place ->
          move(files, place)
          if (layout.isModern) {
            val settings = WorldLayout.settingsIn(place)
            LevelDat.giveSettings(keptLevelDat, settings, logger, "minecraft:${place.name}")
          }
        }
  }

  /** [from] takes the place of [to]; without it, [to] is gone. */
  private fun move(from: File, to: File) {
    delete(to)
    if (!from.exists()) return
    Files.createDirectories(to.parentFile.toPath())
    Files.move(from.toPath(), to.toPath())
  }

  private fun delete(file: File) {
    if (!file.deleteRecursively()) throw IOException("could not replace $file")
  }

  // ── Pull ────────────────────────────────────────────────────────────

  /**
   * Saves and compares on the main thread, then sends the delta on another one. The developer's
   * plugin and those that start with it are disabled by then and stay so, as this server is about
   * to go.
   *
   * When the world asked for is the server's default one, the CLI runs it in native mode. There the
   * files came with the snapshot and not in a push, and the whole level is the world.
   */
  fun handlePull(request: HostPullDeltaRequest) {
    val start = System.currentTimeMillis()
    val spool = File(state, "outgoing-${System.nanoTime()}.bundle")
    val header =
        try {
          collect(request, spool, start)
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) { // As for a push.
          logger.log(Level.WARNING, "Could not collect what has changed", e)
          spool.delete()
          HostFilesDelta(
              requestId = request.requestId,
              status = HostTransferStatus.FAILED,
              durationMs = System.currentTimeMillis() - start,
              message = messageOf(e),
          )
        }
    val look = unkept.of(request.pluginName, files.snapshots(request.worldName))
    threads.background {
      try {
        val isOk = header.status == HostTransferStatus.OK
        val lost = if (isOk) look.changed() else UnkeptData.Changed.NOTHING
        ipc.sendFilesDelta(
            header.copy(lost = lost.plugins, lostFiles = lost.files),
            spool.takeIf { it.exists() },
        )
      } finally {
        spool.delete()
      }
    }
  }

  /** One pull on its way into its bundle. */
  private class Delta(val known: Map<String, FileStamp>, val bundle: BundleWriter) {
    val seen = mutableSetOf<String>()
    val skipped = mutableListOf<String>()
    var changed = 0
  }

  private fun collect(request: HostPullDeltaRequest, spool: File, start: Long): HostFilesDelta {
    SyncPaths.requireSafe(request.pluginName)
    val native = server.worlds.first().name == request.worldName
    // Found out first, as the plugin may unload its world when it is disabled.
    val devWorld = server.getWorld(request.worldName)
    val directories =
        if (native) saveLevel(request) else saveDevWorld(request, devWorld?.worldFolder)
    val levelDat =
        devWorld
            ?.takeIf { layout.isModern && !native && SyncPaths.WORLD in directories }
            ?.let(::levelDatOf)
    Files.createDirectories(state.toPath())
    return spool.outputStream().buffered().use { out ->
      val delta = Delta(request.manifest, BundleWriter(out))
      val single = listOfNotNull(SyncPaths.OPS, SyncPaths.LEVEL_DAT.takeIf { levelDat != null })
      val covered = coveredBy(directories.keys + single, native, request.manifest.keys)
      for ((path, directory) in directories) {
        if (SyncPaths.rootOf(path) !in covered) continue
        // Of those with names of their own, the user may have linked one in.
        if (files.mayBe(path)) delta.addAny(path, directory.toPath())
        else delta.addTree(path, directory)
      }
      if (SyncPaths.OPS in covered) {
        delta.add(SyncPaths.OPS, operators.export().toByteArray())
      }
      if (levelDat != null && SyncPaths.LEVEL_DAT in covered) {
        delta.add(SyncPaths.LEVEL_DAT, levelDat)
      }
      val deleted = request.manifest.keys.filter { SyncPaths.rootOf(it) in covered } - delta.seen
      deleted.forEach(delta.bundle::deleted)
      delta.bundle.finish()
      shared += covered
      HostFilesDelta(
          requestId = request.requestId,
          status = HostTransferStatus.OK,
          changed = delta.changed,
          deleted = deleted.size,
          durationMs = System.currentTimeMillis() - start,
          skipped = delta.skipped,
      )
    }
  }

  /**
   * Saves the one world that the session is played in, which is in [directory] if it is loaded, and
   * says where everything is.
   */
  private fun saveDevWorld(request: HostPullDeltaRequest, directory: File?): Map<String, File> {
    val visited =
        stopping(request.pluginName) {
          others.visited().also {
            val made = files.worldsIn(files.projects(request.worldName))
            saver.save(listOfNotNull(server.getWorld(request.worldName)) + it.values + made)
          }
        }
    return buildMap {
      if (directory?.isDirectory == true) put(SyncPaths.WORLD, directory)
      visited.forEach { (root, dimension) -> put(root, dimension.worldFolder) }
      layout.players.forEach { (name, place) -> put("${SyncPaths.PLAYERS}/$name", place) }
      putPluginData(request.pluginName)
      putAll(files.projects(request.worldName))
    }
  }

  /**
   * Stops all but the server itself, in the order of an ordinary stop, with [saveWorlds] in its
   * place. That is the plugin [name] and those whose data is kept with it, each before those it
   * needs itself. The CLI asks for the files when this server is about to go, and it goes without a
   * shutdown: Propel just stops the VM.
   */
  private fun <T> stopping(name: String, saveWorlds: () -> T): T {
    stop.plugins(dependencies.stopOrder(name))
    stop.players()
    server.savePlayers()
    lists.finishWriting()
    return saveWorlds().also { stop.shutdownHooks() }
  }

  /** The same for a server that is all the project's: its whole level, with the players in it. */
  private fun saveLevel(request: HostPullDeltaRequest): Map<String, File> {
    stopping(request.pluginName, saver::saveLevel)
    return buildMap {
      put(SyncPaths.WORLD, layout.level)
      // Up to 1.21 the nether and the end are beside the level. In it, under the names they have
      // without Bukkit, Paper finds them as it starts, and moves them back.
      if (!layout.isModern) {
        for ((root, name) in LEGACY_DIMENSIONS) {
          val directory = others.find(root)?.let { File(it.worldFolder, name) } ?: continue
          val isTaken = File(layout.level, name).exists()
          if (!isTaken) put("${SyncPaths.WORLD}/$name", directory)
        }
      }
      putPluginData(request.pluginName)
      // The worlds of plugins are in the level already, where that is the place for them.
      putAll(
          files.projects(request.worldName).filterKeys {
            !it.startsWith("${SyncPaths.DIMENSIONS}/")
          }
      )
    }
  }

  private fun MutableMap<String, File>.putPluginData(plugin: String) {
    for (name in dependencies.names.filter(dependencies::cameUp) + plugin) {
      val data = "${SyncPaths.PLUGINS}/$name"
      put(data, File(serverRoot, data))
    }
  }

  /** The roots of these [paths] that this server gives back, of what the CLI has [known]. */
  private fun coveredBy(paths: Set<String>, native: Boolean, known: Set<String>): Set<String> {
    // One of these that is not here any more was deleted, if it ever was here.
    val gone = known.map(SyncPaths::rootOf).filter { files.mayBe(it) && (native || it in shared) }
    val roots = (paths.map(SyncPaths::rootOf) + gone).toSet()
    return if (native) roots else roots.filterTo(mutableSetOf()) { isOurs(it, known) }
  }

  /**
   * Whether this server's files of [root] go on from the CLI's: it got them from there, or the CLI
   * has none. Otherwise a push went wrong, and what is here must not replace what is there.
   */
  private fun isOurs(root: String, known: Set<String>): Boolean =
      root in shared || known.none { SyncPaths.rootOf(it) == root }

  private fun Delta.addTree(path: String, directory: File) {
    val children =
        try {
          Files.list(directory.toPath()).use { stream ->
            stream.sorted(Comparator.comparing { it.fileName.toString() }).toList()
          }
        } catch (_: NoSuchFileException) {
          return
        }
    for (child in children) {
      val fileName = child.fileName.toString()
      if (fileName in IGNORED) continue
      addAny("$path/$fileName", child)
    }
  }

  private fun Delta.addAny(path: String, file: Path) {
    when {
      !SyncPaths.isSafe(path) -> skipped += path
      Files.isDirectory(file, NOFOLLOW_LINKS) -> addTree(path, file.toFile())
      Files.isRegularFile(file, NOFOLLOW_LINKS) -> addFile(path, file)
      Files.exists(file, NOFOLLOW_LINKS) -> skipped += path // A link or stranger.
    }
  }

  private fun Delta.addFile(path: String, file: Path) {
    val before = known[path]
    if (before != null) {
      val stream = openIfPresent(file) ?: return
      if (stream.use(::stampOf) == before) {
        seen += path
        return
      }
    }
    val stream = openIfPresent(file) ?: return
    stream.use { bundle.file(path, it) }
    seen += path
    changed++
  }

  private fun openIfPresent(file: Path): InputStream? =
      try {
        Files.newInputStream(file, NOFOLLOW_LINKS)
      } catch (_: NoSuchFileException) {
        null
      }

  private fun Delta.add(path: String, content: ByteArray) {
    seen += path
    if (stampOf(content.inputStream()) == known[path]) return
    bundle.file(path, content.inputStream())
    changed++
  }

  /** Null when there is none to make it from. The dev world is worth saving without it. */
  private fun levelDatOf(world: World): ByteArray? {
    val own = readLevelDat(File(layout.level, WorldLayout.LEVEL_DAT)) ?: return null
    val file = own.forLevelOf(world, kept = readLevelDat(keptLevelDat))
    return ByteArrayOutputStream().also(file::writeTo).toByteArray()
  }

  private fun readLevelDat(file: File): LevelDat? =
      try {
        LevelDat.read(file)
      } catch (e: IOException) {
        logger.log(Level.WARNING, "Could not read $file", e)
        null
      }

  private companion object {
    /** Says which process has the world open, and nothing about the world. */
    val IGNORED = setOf("session.lock")

    /** What plugins keep their settings and their data in, by the end of the file's name. */
    val STATE =
        Regex(
            """.*\.(ya?ml|json|conf|cfg|ini|toml|properties|txt|dat|nbt|(db|sqlite3?|h2)(-.+)?)""",
            RegexOption.IGNORE_CASE,
        )

    /** The chunks of the other dimensions, in the level or in a world of their own. */
    val LEGACY_DIMENSIONS = mapOf(SyncPaths.NETHER to "DIM-1", SyncPaths.THE_END to "DIM1")
  }
}

/** Mirror of the CLI's `PushFilesRequest`. */
data class HostPushFilesRequest(
    val requestId: String = "",
    val worldName: String = "",
    val pluginName: String = "",
)

/** Mirror of the CLI's `PullDeltaRequest`. */
data class HostPullDeltaRequest(
    val requestId: String = "",
    val worldName: String = "",
    val pluginName: String = "",
    /** What the CLI has, by logical path. */
    val manifest: Map<String, FileStamp> = emptyMap(),
)

/** Mirror of the CLI's `TransferStatus`; serialized as the lowercase value. */
enum class HostTransferStatus {
  @SerializedName("ok") OK,
  @SerializedName("failed") FAILED,
}

/** Mirror of the CLI's `FilesPushed`, sent as a `filesPushed` message. */
data class HostFilesPushed(
    val requestId: String,
    val status: HostTransferStatus,
    val files: Int = 0,
    val bytes: Long = 0,
    val durationMs: Long = 0,
    val message: String? = null,
)

/**
 * Mirror of the CLI's `FilesDelta`, sent as a `filesDelta` message. The chunks of a bundle follow
 * one that is [HostTransferStatus.OK].
 */
data class HostFilesDelta(
    val requestId: String,
    val status: HostTransferStatus,
    val changed: Int = 0,
    val deleted: Int = 0,
    val durationMs: Long = 0,
    val skipped: List<String> = emptyList(),
    /** Plugins that changed their data in this server, which no other one will get. */
    val lost: List<String> = emptyList(),
    /** What has changed beside that, by its name in the server's directory. */
    val lostFiles: List<String> = emptyList(),
    val message: String? = null,
)
