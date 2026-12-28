package dev.propelmc.companion.sync

import com.google.gson.JsonParser
import java.io.File
import java.io.IOException
import java.lang.reflect.InvocationTargetException
import java.util.UUID
import java.util.logging.Level
import java.util.logging.Logger
import org.bukkit.Server

/**
 * The files of the server that say who is on the whitelist, who is banned, and who has ever been
 * here ([USER_CACHE]). It reads them only as it starts, and writes them when one changes. This has
 * a running one read them again.
 *
 * Paper has its server's methods under Minecraft's own names since 1.20.5. Before that only the
 * whitelist can be read again, and the others start over. Main thread only.
 */
internal class PlayerLists(
    private val server: Server,
    private val serverRoot: File,
    private val logger: Logger,
) {
  fun read() {
    server.reloadWhitelist()
    reflecting {
      val players = call(call(server, "getServer"), "getPlayerList")
      for (list in listOf("getBans", "getIpBans")) call(players, list).let { call(it, "load") }
      remember(names(), File(serverRoot, USER_CACHE))
    }
  }

  /** The server writes who was here on another thread, a moment after they came. */
  fun finishWriting() = reflecting {
    val names = names()
    names.javaClass.getMethod("save", Boolean::class.javaPrimitiveType).invoke(names, false)
  }

  /** Whoever `getOfflinePlayerIfCached` knows. Until 1.21.8 they were in another place. */
  private fun names(): Any {
    val minecraft = call(server, "getServer")
    return try {
      call(call(minecraft, "services"), "nameToIdCache")
    } catch (_: NoSuchMethodException) {
      call(minecraft, "getProfileCache")
    }
  }

  private fun remember(cache: Any, file: File) {
    val add = cache.javaClass.methods.single { it.name == "add" && it.parameterCount == 1 }
    val entry = add.parameterTypes[0].getConstructor(UUID::class.java, String::class.java)
    // The file has the latest first, and the cache forgets who came first.
    for ((uuid, name) in listed(file).reversed()) add.invoke(cache, entry.newInstance(uuid, name))
  }

  private fun listed(file: File): List<Pair<UUID, String>> =
      try {
        if (!file.isFile) emptyList()
        else
            JsonParser.parseString(file.readText()).asJsonArray.map {
              val user = it.asJsonObject
              UUID.fromString(user["uuid"].asString) to user["name"].asString
            }
      } catch (@Suppress("TooGenericExceptionCaught") e: RuntimeException) { // Whatever is in it.
        throw IOException("$file is no list of players", e)
      }

  private fun call(on: Any, name: String): Any = on.javaClass.getMethod(name).invoke(on) ?: Unit

  /** None of this is worth a deploy. */
  private fun reflecting(work: () -> Unit) {
    try {
      work()
    } catch (e: InvocationTargetException) {
      logger.log(Level.WARNING, "Could not read who is known to the server", e.targetException)
    } catch (e: IOException) {
      logger.log(Level.WARNING, "Could not read who is known to the server", e)
    } catch (_: ReflectiveOperationException) {
      // See above.
    }
  }

  companion object {
    const val USER_CACHE = "usercache.json"

    /** All of them, by their names in the server's directory. */
    val FILES = setOf("whitelist.json", "banned-players.json", "banned-ips.json", USER_CACHE)
  }
}
