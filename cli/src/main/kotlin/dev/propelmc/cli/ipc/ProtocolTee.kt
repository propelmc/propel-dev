package dev.propelmc.cli.ipc

import com.google.gson.JsonObject
import java.io.File
import java.io.IOException

/**
 * Debug tee for the socket protocol: appends every message crossing the connection — both
 * directions, including the handshake — to [file] as one JSON object per line: `{"at": <epoch ms>,
 * "dir": "send"|"recv", "line": <raw message line>}`.
 *
 * The raw line is stored verbatim (as a string, not re-parsed) so the log is a byte-faithful
 * forensic record and can be replayed through [CompanionWire.decode] in protocol tests. The one
 * exception is the session token, which no log may hold: the handshake is recorded with
 * [HIDDEN_TOKEN] in its place. Best-effort: a failed append never disturbs the live protocol.
 */
internal class ProtocolTee(private val file: File) {
  companion object {
    const val SEND = "send"
    const val RECV = "recv"
    const val HIDDEN_TOKEN = "scrubbed"
  }

  init {
    // Create the log's parent once here rather than per message; a message-time mkdirs would be a
    // syscall on every teed line.
    file.parentFile?.mkdirs()
  }

  @Synchronized
  fun record(direction: String, rawLine: String) {
    try {
      val entry =
          JsonObject().apply {
            addProperty("at", System.currentTimeMillis())
            addProperty("dir", direction)
            addProperty("line", rawLine)
          }
      file.appendText(entry.toString() + "\n")
    } catch (_: IOException) {
      // Forensics must never break the protocol.
    }
  }
}
