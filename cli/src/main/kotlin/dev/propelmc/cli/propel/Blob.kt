package dev.propelmc.cli.propel

import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Path
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.HexFormat

/** Something Propel stores under the SHA-256 of its content. */
internal class Blob(val sha256: String, val body: RequestBody) {
  companion object {
    fun of(bytes: ByteArray) = of(RequestBody.of(bytes))

    fun of(file: Path) = of(RequestBody.of(file))

    /** Reads [body] once for its digest; it is read again if it has to be sent. */
    fun of(body: RequestBody) = Blob(body.open().use(::sha256), body)

    private fun sha256(input: InputStream): String {
      val digest = MessageDigest.getInstance("SHA-256")
      DigestInputStream(input, digest).transferTo(OutputStream.nullOutputStream())
      return HexFormat.of().formatHex(digest.digest())
    }
  }
}
