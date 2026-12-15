package dev.propelmc.cli.testing

import java.net.InetAddress
import java.net.ServerSocket

/**
 * A port of the loopback that nobody listens on, for now. Found by an explicit bind to it: one to
 * every address can be given a port that somebody already has on the loopback alone.
 */
internal fun freePort(): Int =
    ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { it.localPort }
