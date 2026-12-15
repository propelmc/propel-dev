package dev.propelmc.companion.testing

import java.net.InetAddress
import java.net.ServerSocket

/**
 * A port for a companion in a test. The companion listens on every address, and for such a socket
 * macOS hands out ports that another program holds on the loopback alone. Connections from here
 * would then go to that program.
 */
internal fun freePort(): Int =
    ServerSocket(0, 0, InetAddress.getLoopbackAddress()).use { it.localPort }
