package dev.propelmc.cli.testing

import dev.propelmc.cli.instant.CompanionLink
import dev.propelmc.cli.instant.RedefineCapability
import dev.propelmc.cli.ipc.InstantSwapReport
import dev.propelmc.cli.ipc.InstantSwapRequest
import dev.propelmc.cli.ipc.InstantSwapStatus
import dev.propelmc.cli.ipc.InstantWaitResult

/** A scripted connection to a server: by default one that applies every patch it is sent. */
internal class FakeCompanionLink(
    override var capability: RedefineCapability = RedefineCapability.BODY_ONLY
) : CompanionLink {
  override var isConnected = true
  var acceptsSwaps = true
  var answer: (InstantSwapRequest) -> InstantWaitResult = { request ->
    InstantWaitResult.Answered(
        InstantSwapReport(
            requestId = request.requestId,
            status = InstantSwapStatus.OK,
            patched = request.classes.size,
            appliedClasses = request.classes.map { it.fqcn },
        )
    )
  }

  val swaps = mutableListOf<InstantSwapRequest>()

  /** Every status broadcast, as `state` or `state: message`. */
  val statuses = mutableListOf<String>()

  override fun sendStatus(state: String, duration: String?, message: String?): Boolean {
    statuses += listOfNotNull(state, message).joinToString(": ")
    return isConnected
  }

  override fun sendInstantSwap(request: InstantSwapRequest): Boolean {
    if (acceptsSwaps) swaps += request
    return acceptsSwaps
  }

  override fun awaitInstantReport(expectedRequestId: String, timeoutMs: Long): InstantWaitResult =
      answer(swaps.single { it.requestId == expectedRequestId })
}
