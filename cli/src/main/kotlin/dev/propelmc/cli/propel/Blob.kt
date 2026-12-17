package dev.propelmc.cli.propel

import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Path
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.HexFormat

/** Something Propel stores under the SHA-256 of its content. */
internal class Blob(val sha256: String, val body: RequestBody) {

  /** Hands the content to [read], and returns whether it still was what [sha256] says. */
  fun readChecked(read: (InputStream) -> Unit): Boolean =
      body.open().use { sha256Of(it, read) } == sha256

  companion object {
    private val DIGEST = Regex("[0-9a-f]{64}")

    /** Whether [text] is a SHA-256 as Propel writes one, and so nothing else, such as a path. */
    fun isDigest(text: String): Boolean = DIGEST.matches(text)

    fun of(bytes: ByteArray) = of(RequestBody.of(bytes))

    fun of(file: Path) = of(RequestBody.of(file))

    /** Reads [body] once for its digest; it is read again if it has to be sent. */
    fun of(body: RequestBody): Blob {
      val sha256 =
          body.open().use { input ->
            sha256Of(input) { it.transferTo(OutputStream.nullOutputStream()) }
          }
      return Blob(sha256, body)
    }

    /** Of what [read] takes from [input], which is to be all of it. */
    private fun sha256Of(input: InputStream, read: (InputStream) -> Unit): String {
      val digest = MessageDigest.getInstance("SHA-256")
      read(DigestInputStream(input, digest))
      return HexFormat.of().formatHex(digest.digest())
    }
  }
}
