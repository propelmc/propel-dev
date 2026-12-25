package dev.propelmc.companion

import java.io.IOException
import org.bukkit.Server
import org.bukkit.World

/**
 * Saves worlds so that all of them is on the disk when it returns. The CLI fetches the files right
 * after that, and then the server goes without a shutdown: Propel just stops the VM. Main thread
 * only.
 */
internal class WorldSaver(private val server: Server) {

  /** Saves [worlds]. A Paper before 1.21.4 only knows how to do that with all that it has. */
  fun save(worlds: Collection<World>) {
    if (!flush(worlds)) saveAll()
  }

  /** Saves every world, and what belongs to none: the scoreboard, the maps, what commands store. */
  fun saveLevel() {
    saveAll()
    // This is sure to wait for the region files, where Paper has it.
    flush(server.worlds)
  }

  /** False where Paper has no such method. */
  private fun flush(worlds: Collection<World>): Boolean =
      try {
        // Without the flush, it returns before the region files are written.
        worlds.forEach { it.save(true) }
        true
      } catch (_: NoSuchMethodError) {
        false
      }

  /** Also saves a world whose saving is turned off. */
  private fun saveAll() {
    // Not from the console: every player who is an operator would read of it in the chat.
    val nobody = server.createCommandSender {}
    // By its full name, as a plugin may have a command of that name too.
    if (!server.dispatchCommand(nobody, "minecraft:save-all flush")) {
      throw IOException("this server has no command that saves its worlds")
    }
  }
}
