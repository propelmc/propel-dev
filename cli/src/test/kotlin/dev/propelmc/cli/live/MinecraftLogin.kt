package dev.propelmc.cli.live

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.propelmc.cli.propel.HostAddress
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.UUID

/** As much of Minecraft's protocol as it takes to ask for a login and to hear the answer. */
internal class MinecraftLogin(private val address: HostAddress) {

  /** The first thing a server says to a login: a refusal, or anything else once it is let in. */
  sealed interface Answer {
    object Accepted : Answer

    data class Refused(val reason: String) : Answer
  }

  /** The protocol version the server speaks, from its answer in the server list. */
  fun protocol(): Int =
      connected(STATUS, protocol = -1) { input, out ->
        out.packet(0) {}
        input.packet { id ->
          check(id == 0) { "packet $id in answer to a status request" }
          val status = JsonParser.parseString(string()).asJsonObject
          status.getAsJsonObject("version").get("protocol").asInt
        }
      }

  /** Logs in as [name] on a server without authentication. Waits as long as the server does. */
  fun login(name: String, protocol: Int): Answer =
      connected(LOGIN, protocol) { input, out ->
        val uuid = UUID.nameUUIDFromBytes("OfflinePlayer:$name".toByteArray())
        out.packet(0) {
          string(name)
          writeLong(uuid.mostSignificantBits)
          writeLong(uuid.leastSignificantBits)
        }
        input.packet { id -> if (id == 0) Answer.Refused(textOf(string())) else Answer.Accepted }
      }

  private fun textOf(component: String): String {
    val json = JsonParser.parseString(component)
    return (json as? JsonObject)?.get("text")?.asString ?: json.asString
  }

  private fun <T> connected(
      next: Int,
      protocol: Int,
      talk: (DataInputStream, DataOutputStream) -> T,
  ): T =
      Socket().use { socket ->
        socket.connect(InetSocketAddress(address.host, address.port), TIMEOUT_MS)
        socket.soTimeout = TIMEOUT_MS
        val out = DataOutputStream(socket.getOutputStream())
        out.packet(0) {
          varInt(protocol)
          string(address.host)
          writeShort(address.port)
          varInt(next)
        }
        talk(DataInputStream(socket.getInputStream()), out)
      }

  private fun DataOutputStream.packet(id: Int, body: DataOutputStream.() -> Unit) {
    val bytes = ByteArrayOutputStream()
    DataOutputStream(bytes).apply {
      varInt(id)
      body()
    }
    val framed = ByteArrayOutputStream()
    DataOutputStream(framed).varInt(bytes.size())
    bytes.writeTo(framed)
    write(framed.toByteArray())
    flush()
  }

  private fun <T> DataInputStream.packet(body: DataInputStream.(Int) -> T): T {
    val content = DataInputStream(readNBytes(varInt()).inputStream())
    return content.body(content.varInt())
  }

  private fun DataOutputStream.varInt(value: Int) {
    var left = value
    while (left and 0x7f.inv() != 0) {
      writeByte(left and 0x7f or 0x80)
      left = left ushr 7
    }
    writeByte(left)
  }

  private fun DataInputStream.varInt(): Int {
    var value = 0
    var shift = 0
    while (true) {
      val byte = readUnsignedByte()
      value = value or (byte and 0x7f shl shift)
      if (byte and 0x80 == 0) return value
      shift += 7
    }
  }

  private fun DataOutputStream.string(text: String) {
    val bytes = text.toByteArray()
    varInt(bytes.size)
    write(bytes)
  }

  private fun DataInputStream.string(): String = readNBytes(varInt()).decodeToString()

  private companion object {
    const val STATUS = 1
    const val LOGIN = 2
    const val TIMEOUT_MS = 30_000
  }
}
