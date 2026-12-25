package dev.propelmc.companion.host

import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Path
import kotlin.io.path.writeText
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir

/** [LoopbackPorts] in `/proc/net/tcp` and `tcp6` as Linux writes them. */
class LoopbackPortsTest {
  @TempDir lateinit var directory: Path

  private fun table(vararg sockets: String): Path {
    val header = "  sl  local_address rem_address   st tx_queue rx_queue tr tm->when retrnsmt"
    val rows = sockets.mapIndexed { i, socket ->
      "   $i: $socket 00000000:00000000 00:00000000 00000000"
    }
    return directory.resolve("tcp${sockets.hashCode()}").apply {
      writeText((listOf(header) + rows).joinToString("\n"))
    }
  }

  private fun find(vararg sockets: String) = LoopbackPorts.find(listOf(table(*sockets)))

  @Test
  fun `only what listens on a loopback address counts, of either kind`() {
    assertEquals(listOf(8080), find("0100007F:1F90 00000000:0000 0A"))
    assertEquals(listOf(8080), find("0201007F:1F90 00000000:0000 0A"), "127.0.1.2")
    val one = "00000000000000000000000001000000"
    val mapped = "0000000000000000FFFF00000100007F"
    val none = "00000000000000000000000000000000"
    assertEquals(listOf(8080, 8081), find("$one:1F91 $none:0000 0A", "$mapped:1F90 $none:0000 0A"))

    assertEquals(emptyList<Int>(), find("00000000:1F90 00000000:0000 0A"), "every address")
    assertEquals(emptyList<Int>(), find("$none:1F90 $none:0000 0A"), "every address, of both kinds")
    assertEquals(emptyList<Int>(), find("7F00000A:1F90 00000000:0000 0A"), "10.0.0.127")
    assertEquals(emptyList<Int>(), find("0100007F:1F90 0100007F:9C40 01"), "a connection")
  }

  @Test
  fun `one that somebody else has for everybody is fine`() {
    val inside = table("0100007F:1F90 00000000:0000 0A", "0100007F:1F91 00000000:0000 0A")
    val everybody = table("00000000:1F90 00000000:0000 0A")
    assertEquals(listOf(8081), LoopbackPorts.find(listOf(inside, everybody)))
  }

  @Test
  fun `where there are no such lists, or they are of another kind, there is nothing to tell`() {
    assertEquals(emptyList<Int>(), LoopbackPorts.find(listOf(directory.resolve("none"))))
    assertEquals(emptyList<Int>(), find("something else 0A 0A"))
  }

  @Test
  @EnabledOnOs(OS.LINUX)
  fun `the sockets of this very machine`() {
    ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { inside ->
      ServerSocket(0).use { everybody ->
        val found = LoopbackPorts.find()
        assertTrue(inside.localPort in found, "$found")
        assertFalse(everybody.localPort in found, "$found")
      }
    }
  }
}
