package dev.propelmc.companion.testing

import java.io.File
import org.bukkit.World
import org.bukkit.WorldCreator
import org.mockbukkit.mockbukkit.ServerMock
import org.mockbukkit.mockbukkit.world.WorldMock

/**
 * MockBukkit with world directories below [root], laid out as Paper lays them out: as in 1.21, or
 * with [modern] as in 26.3. What a real server does with the files in them is beyond it, but for
 * one thing that matters here: from 26 on, creating a world moves one of the old layout to its new
 * place.
 */
internal class WorldsServerMock(val root: File, private val modern: Boolean = false) :
    ServerMock() {
  /** The names of the worlds that were saved with their chunks, in order. */
  val saved = mutableListOf<String>()
  var playerSaves = 0
    private set

  /** Whether the next world fails to load, which a server says with a null. */
  var refusesWorlds = false

  fun addDefaultWorld(name: String = VOID): World {
    val folder =
        if (modern) File(root, "$name/dimensions/minecraft/overworld") else File(root, name)
    return FolderWorld(WorldCreator(name), folder).also(::addWorld)
  }

  override fun createWorld(creator: WorldCreator): World? {
    if (refusesWorlds) return null
    val legacy = File(root, creator.name())
    val folder =
        if (modern) File(root, "$VOID/dimensions/minecraft/${creator.name().lowercase()}")
        else legacy
    if (modern && File(legacy, "level.dat").isFile) {
      folder.parentFile.mkdirs()
      check(legacy.renameTo(folder))
      File(folder, "level.dat").delete()
    }
    folder.mkdirs()
    return FolderWorld(creator, folder).also(::addWorld)
  }

  override fun savePlayers() {
    playerSaves++
  }

  private inner class FolderWorld(creator: WorldCreator, private val folder: File) :
      WorldMock(creator) {
    override fun getWorldFolder(): File = folder

    override fun save(flush: Boolean) {
      check(flush) { "an unflushed save returns before the files are written" }
      saved += name
    }
  }

  companion object {
    const val VOID = "_propel_void"
  }
}
