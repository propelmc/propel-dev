package dev.propelmc.companion.testing

import java.io.File
import java.util.UUID
import java.util.function.Consumer
import net.kyori.adventure.text.Component
import org.bukkit.Material
import org.bukkit.World
import org.bukkit.WorldCreator
import org.bukkit.command.CommandSender
import org.mockbukkit.mockbukkit.command.ConsoleCommandSenderMock
import org.mockbukkit.mockbukkit.util.UnsafeValuesMock
import org.mockbukkit.mockbukkit.world.WorldMock

/**
 * MockBukkit with world directories below [root], laid out as Paper lays them out: as in 1.21, or
 * with [modern] as in 26.3. What a real server does with the files in them is beyond it, but for
 * one thing that matters here: from 26 on, creating a world moves one of the old layout to its new
 * place.
 */
internal class WorldsServerMock(val root: File, private val modern: Boolean = false) :
    AliasesServerMock() {
  /** The names of the worlds that were saved with their chunks, in order. */
  val saved = mutableListOf<String>()
  var playerSaves = 0
    private set

  /** The server's own commands that were run, in order. MockBukkit has none of them. */
  val commands = mutableListOf<String>()

  /** A server without them says so by its answer. */
  var hasOwnCommands = true

  /** Whether this is a server of 1.21.4 or later, which can save one world with its chunks. */
  var savesOneWorld = true

  /** Whether this is a server of 1.21.9 or later, which can have another world to respawn in. */
  var hasRespawnWorld = true

  override fun setRespawnWorld(world: World) {
    if (!hasRespawnWorld) throw NoSuchMethodError("setRespawnWorld")
    super.setRespawnWorld(world)
  }

  override fun dispatchCommand(sender: CommandSender, commandLine: String): Boolean {
    if (!commandLine.startsWith("minecraft:")) return super.dispatchCommand(sender, commandLine)
    check(sender !== consoleSender) { "every operator would read of it in the chat" }
    if (!hasOwnCommands) return false
    commands += commandLine
    if (commandLine == "minecraft:save-all flush" && !savesOneWorld) saved += worlds.map { it.name }
    return true
  }

  override fun createCommandSender(feedback: Consumer<in Component>): CommandSender =
      object : ConsoleCommandSenderMock() {}

  /** Runs as somebody asks for a material from before 1.13, on their thread. */
  @Volatile var onLegacyMaterial: () -> Unit = {}

  private val unsafe =
      object : UnsafeValuesMock() {
        override fun fromLegacy(material: Material?): Material? {
          onLegacyMaterial()
          return Material.STONE
        }
      }

  // Nullable, as MockBukkit asks for it before this class has its fields.
  @Suppress("DEPRECATION", "UNNECESSARY_SAFE_CALL", "USELESS_ELVIS")
  override fun getUnsafe(): UnsafeValuesMock = unsafe ?: super.getUnsafe()

  override fun getPluginsFolder() = File(root, "plugins")

  /** Whether the next world fails to load, which a server says with a null. */
  var refusesWorlds = false

  fun addDefaultWorld(name: String = VOID): World {
    val folder =
        if (modern) File(root, "$name/dimensions/minecraft/overworld") else File(root, name)
    return FolderWorld(WorldCreator(name), folder).also(::addWorld)
  }

  /** Adds the nether and the end of the default world, as a server that allows them starts with. */
  fun addOtherDimensions() {
    for (creator in
        listOf(
            WorldCreator("${VOID}_nether").environment(World.Environment.NETHER),
            WorldCreator("${VOID}_the_end").environment(World.Environment.THE_END),
        )) checkNotNull(createWorld(creator))
  }

  override fun createWorld(creator: WorldCreator): World? {
    if (refusesWorlds) return null
    val legacy = File(root, creator.name())
    // The default world's own two go by the names that Minecraft has for them.
    val key = creator.name().lowercase().replace("${VOID}_nether", "the_nether")
    val folder =
        if (modern) File(root, "$VOID/dimensions/minecraft/${key.removePrefix("${VOID}_")}")
        else legacy
    if (modern && File(legacy, "level.dat").isFile) {
      folder.parentFile.mkdirs()
      check(legacy.renameTo(folder))
      File(folder, "level.dat").delete()
    }
    folder.mkdirs()
    return FolderWorld(creator, folder).also(::addWorld)
  }

  /** Minecraft's own server behind this one, as CraftBukkit has it, but for the field's owner. */
  open class Minecraft {
    private var hasStopped = false

    fun hasStopped() = hasStopped

    /** The lists that were read again, and who the server remembers. */
    val read = mutableListOf<String>()
    val known = linkedMapOf<UUID, String>()

    fun getPlayerList() = PlayerList()

    fun services() = Services()

    inner class PlayerList {
      fun getBans() = Bans("bans")

      fun getIpBans() = Bans("ipBans")
    }

    inner class Bans(private val name: String) {
      fun load() {
        read += name
      }
    }

    inner class Services {
      fun nameToIdCache() = Names()
    }

    inner class Names {
      fun add(who: NameAndId) {
        known[who.id] = who.name
      }

      fun save(@Suppress("UNUSED_PARAMETER") later: Boolean) = onSaveNames()
    }

    var onSaveNames: () -> Unit = {}
  }

  class NameAndId(val id: UUID, val name: String)

  val minecraft: Minecraft = object : Minecraft() {}

  @Suppress("unused") // By reflection.
  fun getServer(): Minecraft = minecraft

  override fun reloadWhitelist() {
    minecraft.read += "whitelist"
  }

  override fun isStopping() = minecraft.hasStopped()

  var onSavePlayers: () -> Unit = {}

  override fun savePlayers() {
    onSavePlayers()
    playerSaves++
  }

  private inner class FolderWorld(creator: WorldCreator, private val folder: File) :
      WorldMock(creator) {
    override fun getWorldFolder(): File = folder

    override fun save(flush: Boolean) {
      if (!savesOneWorld) throw NoSuchMethodError("save")
      check(flush) { "an unflushed save returns before the files are written" }
      saved += name
    }
  }

  companion object {
    const val VOID = "_propel_void"
  }
}
