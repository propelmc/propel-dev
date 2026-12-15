package dev.propelmc.companion.sync

import com.google.gson.GsonBuilder
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParseException
import java.io.IOException
import java.util.UUID
import org.bukkit.Server

/**
 * The server's operators as `.propel/ops.json` keeps them between servers: each one's `uuid` and
 * `name`, as in the server's own `ops.json`. The server reads that file only when it starts, long
 * before a push, so this goes through its API. Main thread only.
 */
class Operators(private val server: Server) {
  private val gson = GsonBuilder().setPrettyPrinting().create()

  /** The server does not know the name of a player who hasn't joined since it started. */
  private val names = mutableMapOf<UUID, String>()

  /**
   * Makes exactly the players in [json] operators. Throws an [IOException] when it isn't a list.
   */
  fun replaceWith(json: String) {
    val listed = parse(json)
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
          }
      )
    }
    return gson.toJson(list) + "\n"
  }

  private fun parse(json: String): Map<UUID, String> {
    val list =
        try {
          gson.fromJson(json, JsonArray::class.java) ?: JsonArray()
        } catch (e: JsonParseException) {
          throw IOException("ops.json is no list of operators: ${e.message}", e)
        }
    return list.associate { uuidIn(it) to it.text("name").orEmpty() }
  }

  private fun uuidIn(entry: JsonElement): UUID {
    val uuid = entry.text("uuid") ?: throw IOException("ops.json has an entry without a uuid")
    return try {
      UUID.fromString(uuid)
    } catch (e: IllegalArgumentException) {
      throw IOException("ops.json has an entry with an invalid uuid", e)
    }
  }

  private fun JsonElement.text(name: String): String? =
      (this as? JsonObject)?.get(name)?.takeIf { it.isJsonPrimitive }?.asString
}
