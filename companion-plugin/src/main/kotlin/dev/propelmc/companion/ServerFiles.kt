package dev.propelmc.companion

import dev.propelmc.companion.sync.PlayerLists
import dev.propelmc.companion.sync.SyncPaths
import java.io.File
import org.bukkit.Server
import org.bukkit.World

/**
 * What else there is in the server's directory that has to go on with the project: the folder of a
 * plugin that keeps its files outside of `plugins`, a world that a plugin has made, who is on the
 * whitelist, who is banned and who has ever been here. Everybody expects it to be there after a
 * restart.
 *
 * Nobody says which plugin a file is from. So an entry of the directory is the project's if the
 * server had none of that name before its first files came: until then only the server itself has
 * run, and the plugins that start over from the snapshot. **What those have made is theirs**, and
 * is left alone: they run by now, and would neither read other files nor keep them. Natively all is
 * the project's, as its files are there before anybody starts.
 *
 * Main thread only.
 */
internal class ServerFiles(
    private val server: Server,
    private val serverRoot: File,
    private val others: OtherDimensions,
) {
  /** The roots that were here before the first files came. Null as long as none have. */
  private var snapshots: Set<String>? = null

  /** The first files are about to be put in place, for a server that plays in [devWorld]. */
  fun filesCome(devWorld: String) {
    if (snapshots != null) return
    // Another session's plugin may have made a world by the name that this one plays in.
    val worlds = worldsOfTheServer(devWorld).mapNotNull(::rootAt)
    snapshots = entries(devWorld).keys + worlds - LISTS
  }

  /** The reverse of [placeOf]. Null for a [place] that is no root. */
  private fun rootAt(place: File): String? {
    val worlds = dimensions?.absoluteFile?.normalize()
    return when {
      place.parentFile == serverRoot.absoluteFile.normalize() -> "${SyncPaths.SERVER}/${place.name}"
      worlds == null || place.parentFile?.parentFile != worlds -> null
      else -> "${SyncPaths.DIMENSIONS}/${place.parentFile.name}/${place.name}"
    }
  }

  /** Whether the file or directory [root] may be replaced, or is the snapshot's. */
  fun isProjects(root: String): Boolean = root !in snapshots.orEmpty()

  /** Whether [root] is one of a kind that the project may have. */
  fun mayBe(root: String): Boolean =
      when (root.substringBefore('/')) {
        SyncPaths.SERVER -> '/' in root && !isServers(root.substringAfter('/'))
        SyncPaths.DIMENSIONS -> dimensions != null && root.count { it == '/' } == 2
        else -> false
      }

  /** Where [root] is, or is to be. */
  fun placeOf(root: String): File {
    val (kind, path) = root.split('/', limit = 2)
    return if (kind == SyncPaths.DIMENSIONS) File(checkNotNull(dimensions), path)
    else File(serverRoot, path)
  }

  /** What the project has here, beside [devWorld], by its root. */
  fun projects(devWorld: String): Map<String, File> = entries(devWorld).filterKeys(::isProjects)

  /** What the snapshot has brought, by its name for the user: nobody keeps it if it changes. */
  fun snapshots(devWorld: String): Map<String, File> =
      entries(devWorld).filterKeys { !isProjects(it) }.mapKeys { it.key.substringAfter('/') }

  /** The loaded worlds among what the project [has]. */
  fun worldsIn(has: Map<String, File>): List<World> {
    val places = has.values.map { it.absoluteFile.normalize() }
    return server.worlds.filter { world ->
      val directory = world.worldFolder.absoluteFile.normalize()
      places.any(directory::startsWith)
    }
  }

  private fun entries(devWorld: String): Map<String, File> {
    val worlds = worldsOfTheServer(devWorld)
    val inServer =
        serverRoot
            .listFiles()
            .orEmpty()
            .filterNot { isServers(it.name) }
            .associateBy { "${SyncPaths.SERVER}/${it.name}" }
    val made =
        dimensions
            ?.listFiles()
            .orEmpty()
            .flatMap { it.listFiles().orEmpty().toList() }
            .associateBy { "${SyncPaths.DIMENSIONS}/${it.parentFile.name}/${it.name}" }
    return (inServer + made).filterValues { it.absoluteFile.normalize() !in worlds }
  }

  private val layout
    get() = WorldLayout.of(server, serverRoot)

  /** Where Minecraft has the worlds since 26. */
  private val dimensions: File?
    get() = layout.takeIf { it.isModern }?.let { File(it.level, SyncPaths.DIMENSIONS) }

  /** Those that go by names of their own: the level with its nether and end, and the dev world. */
  private fun worldsOfTheServer(devWorld: String): Set<File> {
    val names = OtherDimensions.ROOTS.keys.map(others::nameOf) + devWorld + WORLD_OF_WARMUP
    val loaded = OtherDimensions.ROOTS.keys.mapNotNull(others::find) + server.worlds.first()
    val places = names.flatMap(layout::candidates) + loaded.map { it.worldFolder } + layout.level
    return places.mapTo(mutableSetOf()) { it.absoluteFile.normalize() }
  }

  /** What every server has, or makes as it runs. How it is set up is for `propel.toml` to say. */
  private fun isServers(name: String): Boolean =
      name in SERVERS_OWN ||
          name.startsWith(".") ||
          name.endsWith(".jar") ||
          name.startsWith("hs_err_pid")

  companion object {
    /** What the roots that are for this begin with. */
    val KINDS = setOf(SyncPaths.SERVER, SyncPaths.DIMENSIONS)

    private const val WORLD_OF_WARMUP = WorldRefresher.WARMUP_WORLD_NAME

    /** The files that every server has, and yet what is in them is the project's. */
    val LISTS = PlayerLists.FILES.map { "${SyncPaths.SERVER}/$it" }.toSet()

    private val SERVERS_OWN =
        setOf(
            SyncPaths.PLUGINS,
            SyncPaths.OPS, // It goes by itself.
            "bukkit.yml",
            "bundler",
            "cache",
            "commands.yml",
            "config",
            "crash-reports",
            "debug",
            "eula.txt",
            "help.yml",
            "libraries",
            "logs",
            "paper.yml",
            "permissions.yml",
            "pufferfish.yml",
            "purpur.yml",
            "server-icon.png",
            "server.properties",
            "spigot.yml",
            "version_history.json",
            "versions",
        )
  }
}
