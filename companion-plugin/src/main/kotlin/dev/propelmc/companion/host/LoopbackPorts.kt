package dev.propelmc.companion.host

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

/**
 * The ports that this server listens on at 127.0.0.1 or ::1 alone. They answer inside the server
 * and nowhere else, also when Propel forwards them, which looks like a plugin that does not work.
 */
internal object LoopbackPorts {
  private const val LISTENS = "0A"
  private const val ADDRESS = 1
  private const val STATE = 3
  private const val HEX = 16

  /** ::1, as the kernel writes it: in words of four bytes, each the other way round. */
  private const val LOOPBACK_6 = "00000000000000000000000001000000"

  /** ::ffff:127.0.0.1, which is how Java has an IPv4 address on a socket for both kinds. */
  private const val MAPPED_4 = "0000000000000000FFFF0000"

  /** 127.x.x.x, whose first byte is the last one. */
  private const val LOOPBACK_4 = "7F"
  private const val LENGTH_4 = 8

  /** [tables] are the kernel's lists of sockets. Empty where there are none, or none to read. */
  fun find(
      tables: List<Path> = listOf(Path.of("/proc/net/tcp"), Path.of("/proc/net/tcp6"))
  ): List<Int> {
    val listening = tables.flatMap(::linesOf).mapNotNull(::listenerIn)
    val (inside, others) = listening.partition { (address, _) -> isLoopback(address) }
    return (inside.map { it.second }.toSet() - others.map { it.second }.toSet()).sorted()
  }

  private fun linesOf(table: Path): List<String> =
      try {
        Files.readAllLines(table)
      } catch (_: IOException) {
        emptyList()
      }

  /** Its address and port, if the socket of [line] listens. */
  private fun listenerIn(line: String): Pair<String, Int>? {
    val columns = line.trim().split(Regex("\\s+"))
    if (columns.getOrNull(STATE) != LISTENS) return null
    val (address, port) = columns[ADDRESS].split(':').takeIf { it.size == 2 } ?: return null
    return port.toIntOrNull(HEX)?.let { address to it }
  }

  private fun isLoopback(address: String): Boolean {
    if (address == LOOPBACK_6) return true
    val ipv4 = address.removePrefix(MAPPED_4)
    return ipv4.length == LENGTH_4 && ipv4.endsWith(LOOPBACK_4)
  }
}
