package dev.propelmc.cli.instant

import dev.propelmc.cli.ipc.InstantSwapRequest
import dev.propelmc.cli.ipc.InstantWaitResult

/** What [InstantLane] needs from the connection to the running server's companion. */
internal interface CompanionLink {
  /** False once the server is gone. */
  val isConnected: Boolean

  /** What the server's JVM can redefine in place. */
  val capability: RedefineCapability

  /** Broadcasts the build's state in the game. Best effort: false when it could not be sent. */
  fun sendStatus(state: String, duration: String? = null, message: String? = null): Boolean

  fun sendInstantSwap(request: InstantSwapRequest): Boolean

  fun awaitInstantReport(expectedRequestId: String, timeoutMs: Long): InstantWaitResult
}
