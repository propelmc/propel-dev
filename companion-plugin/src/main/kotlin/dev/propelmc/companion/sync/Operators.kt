package dev.propelmc.companion.sync

import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParseException
import java.io.IOException
import java.util.UUID
import org.bukkit.Server

/**
 * The server's operators as `.propel/ops.json` keeps them between servers, in the form of the
 * server's own `ops.json`. Only each one's `uuid` and `name` are read back. The server reads that
 * file only when it starts, long before a push, so this goes through its API. Main thread only.
 */
class Operators(private val server: Server) {
  private val gson = GsonBuilder().setPrettyPrinting().create()

  /** The server does not know the name of a player who hasn't joined since it started. */
  private val names = mutableMapOf<UUID, String>()

  /**
   * Makes exactly the players in [json] operators. Throws an [IOException] when it isn't a list.
   */
  fun replaceWith(json: String) {
    val listed = playersIn(json, SyncPaths.OPS)
    for (player in server.operators) if (player.uniqueId !in listed) player.isOp = false
    for (uuid in listed.keys) server.getOfflinePlayer(uuid).isOp = true
    names += listed
  }

  fun export(): String {
    val list = JsonArray()
    for (player in server.operators.sortedBy { it.uniqueId.toString() }) {
      val name = player.name?.takeIf { it.isNotBlank() } ?: names[player.uniqueId] ?: ""
      list.add(
          JsonObject().apply {
            addProperty("uuid", player.uniqueId.toString())
            addProperty("name", name)
            // For the server's own ops.json, which this becomes in native mode: without a level,
            // the server makes somebody an operator who may do nothing.
            addProperty("level", LEVEL)
            addProperty("bypassesPlayerLimit", false)
          }
      )
    }
    return gson.toJson(list) + "\n"
  }

  private companion object {
    /** What the server gives a new operator, unless told otherwise. */
    const val LEVEL = 4
  }
}

/**
 * The names in [json], a list of players as the server's [file] is one, by who they are and in its
 * order. Throws an [IOException] when it isn't one.
 */
internal fun playersIn(json: String, file: String): Map<UUID, String> {
  val list =
      try {
        Gson().fromJson(json, JsonArray::class.java) ?: JsonArray()
      } catch (e: JsonParseException) {
        throw IOException("$file is no list of players: ${e.message}", e)
      }
  return list.associate { uuidIn(it, file) to it.text("name").orEmpty() }
}

private fun uuidIn(entry: JsonElement, file: String): UUID {
  val uuid = entry.text("uuid") ?: throw IOException("$file has an entry without a uuid")
  return try {
    UUID.fromString(uuid)
  } catch (e: IllegalArgumentException) {
    throw IOException("$file has an entry with an invalid uuid", e)
  }
}

private fun JsonElement.text(name: String): String? =
    (this as? JsonObject)?.get(name)?.takeIf { it.isJsonPrimitive }?.asString
