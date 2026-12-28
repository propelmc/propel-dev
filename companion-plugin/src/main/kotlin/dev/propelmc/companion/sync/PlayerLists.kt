package dev.propelmc.companion.sync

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
    reflecting("Could not read who is known to the server") {
      val players = call(call(server, "getServer"), "getPlayerList")
      for (list in listOf("getBans", "getIpBans")) get(call(players, list), "load")
      remember(names(), File(serverRoot, USER_CACHE))
    }
  }

  /** The server writes who was here on another thread, a moment after they came. */
  fun finishWriting() =
      reflecting("The server could not write who it knows") {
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
    if (!file.isFile) return
    val add = cache.javaClass.methods.single { it.name == "add" && it.parameterCount == 1 }
    val entry = add.parameterTypes[0].getConstructor(UUID::class.java, String::class.java)
    // The file has the latest first, and the cache forgets who came first.
    for ((uuid, name) in playersIn(file.readText(), file.name).entries.reversed()) {
      if (name.isNotEmpty()) add.invoke(cache, entry.newInstance(uuid, name))
    }
  }

  private fun call(on: Any, name: String): Any =
      get(on, name) ?: throw ReflectiveOperationException("$name() of $on has nothing")

  private fun get(on: Any, name: String): Any? = on.javaClass.getMethod(name).invoke(on)

  /** None of this is worth a deploy. [problem] is for the log. */
  private fun reflecting(problem: String, work: () -> Unit) {
    try {
      work()
    } catch (e: InvocationTargetException) {
      logger.log(Level.WARNING, problem, e.targetException)
    } catch (e: IOException) {
      logger.log(Level.WARNING, problem, e)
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
