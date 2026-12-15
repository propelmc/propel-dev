package dev.propelmc.companion

import com.google.gson.Gson
import com.google.gson.JsonParseException
import java.io.File
import java.io.IOException
import org.bukkit.event.EventHandler
import org.bukkit.event.Listener
import org.bukkit.event.player.PlayerJoinEvent

/**
 * Ops every joining player, so nobody has to type `/op` on their own dev server.
 *
 * Names listed in `.propel-dev/op-banlist.json` are skipped, which is how a deop persists: the CLI
 * writes the file and this listener honours it on every join.
 */
class AutoOpListener(serverDir: File) : Listener {
  private val banlistFile = File(serverDir, ".propel-dev/op-banlist.json")
  private val gson = Gson()

  @EventHandler
  fun onPlayerJoin(event: PlayerJoinEvent) {
    if (event.player.isOp) return
    if (event.player.name in readBanlist()) return
    event.player.isOp = true
  }

  private fun readBanlist(): Set<String> {
    if (!banlistFile.exists()) return emptySet()
    return try {
      gson
          .fromJson(banlistFile.readText(), Array<String?>::class.java)
          .orEmpty()
          .filterNotNull()
          .toSet()
    } catch (_: JsonParseException) {
      emptySet() // A damaged list must not stop anybody from joining.
    } catch (_: IOException) {
      emptySet()
    }
  }
}
