package dev.propelmc.cli.server

import com.google.gson.Gson
import com.google.gson.JsonParseException
import com.google.gson.reflect.TypeToken
import dev.propelmc.cli.propel.Blob
import dev.propelmc.cli.propel.ResolvedPlugin
import dev.propelmc.cli.util.rethrowInterrupt
import java.io.IOException
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import kotlin.io.path.deleteIfExists

/**
 * What Propel Dev keeps for all of a user's projects. Nothing in it is ever missed: it can be
 * deleted at any time, and what is wrong with it only costs the time it would have saved.
 */
internal class DevCache(directory: Path) {
  /** The jars of plugins from elsewhere. */
  val blobs = BlobCache(directory.resolve("blobs"))

  /** Which snapshot a request came to. */
  val snapshotIds = SnapshotIdCache(directory.resolve("snapshots.json"))

  /** Which jars a request came to. */
  val resolvedPlugins = ResolvedPluginCache(directory.resolve("plugins.json"))

  companion object {
    fun ofThisUser() = DevCache(Path.of(System.getProperty("user.home"), ".propel", "dev-cache"))
  }
}

/** Files by the SHA-256 of their content. One that is here never changes. */
internal class BlobCache(private val directory: Path) {

  /** The file with this digest, if it is here and still is what it was. */
  fun find(sha256: String): Path? {
    val file = fileOf(sha256)
    return file.takeIf { Files.isRegularFile(it) && Blob.of(it).sha256 == sha256 }
  }

  /**
   * The file with this digest, which [download] gets if it is not here. It is put in its place only
   * once it is complete and has the digest.
   */
  fun get(sha256: String, download: (OutputStream) -> Unit): Path {
    find(sha256)?.let {
      return it
    }
    val target = fileOf(sha256)
    replace(target) { unfinished ->
      Files.newOutputStream(unfinished).use(download)
      val actual = Blob.of(unfinished).sha256
      if (actual != sha256) throw IOException("expected sha256:$sha256, but got sha256:$actual")
    }
    return target
  }

  private fun fileOf(sha256: String): Path {
    require(DIGEST.matches(sha256)) { "not a SHA-256 digest" } // Or it might be any path.
    return directory.resolve("$sha256.jar")
  }

  private companion object {
    val DIGEST = Regex("[0-9a-f]{64}")
  }
}

/**
 * Remembers which snapshot Propel answered a request with, by the request's digest. To ask again,
 * Propel has to look up the newest build of Paper, and would build what it does not have.
 *
 * Only a hint: whoever reads an id here asks Propel whether a server can still start from it.
 */
internal class SnapshotIdCache(file: Path) {
  private val hints = HintFile(file)

  fun find(digest: String): String? = hints.find(digest)

  fun remember(digest: String, snapshot: String) = hints.remember(digest, snapshot)
}

/**
 * Remembers which jars Propel answered a request for plugins with, by the request's digest. What
 * has been published under a version stays what it is.
 */
internal class ResolvedPluginCache(file: Path) {
  private val hints = HintFile(file)

  /** In the order of the request. */
  fun find(digest: String): List<ResolvedPlugin>? {
    val plugins =
        hints.find(digest)?.lines()?.map {
          ResolvedPlugin(filename = it.substringAfter(' '), sha256 = it.substringBefore(' '))
        }
    return plugins?.takeIf { all -> all.all { it.isSound } }
  }

  fun remember(digest: String, plugins: List<ResolvedPlugin>) =
      hints.remember(digest, plugins.joinToString("\n") { "${it.sha256} ${it.filename}" })
}

/** A few strings by the digest of what they are about. One that cannot be read is empty. */
private class HintFile(private val file: Path) {

  fun find(digest: String): String? = read()[digest]?.takeIf { it.isNotBlank() }

  fun remember(digest: String, hint: String) {
    val known = read()
    if (known[digest] == hint) return
    // The newest last, and the oldest goes first.
    val entries = (known - digest).toList() + (digest to hint)
    try {
      replace(file) { Files.writeString(it, Gson().toJson(entries.takeLast(MAX_HINTS).toMap())) }
    } catch (e: IOException) {
      e.rethrowInterrupt() // Otherwise there is none next time.
    }
  }

  private fun read(): Map<String, String?> =
      try {
        Gson().fromJson(Files.readString(file), HINTS) ?: emptyMap()
      } catch (e: IOException) {
        e.rethrowInterrupt()
        emptyMap()
      } catch (_: JsonParseException) {
        emptyMap()
      }

  private companion object {
    /** A project seldom has more than a few. */
    const val MAX_HINTS = 64
    val HINTS = object : TypeToken<Map<String, String?>>() {}
  }
}

/** Has [write] make the whole file, as another session may read [target] at any time. */
private fun replace(target: Path, write: (Path) -> Unit) {
  Files.createDirectories(target.parent)
  val unfinished = Files.createTempFile(target.parent, "unfinished", ".tmp")
  try {
    write(unfinished)
    Files.move(unfinished, target, ATOMIC_MOVE, REPLACE_EXISTING)
  } finally {
    unfinished.deleteIfExists()
  }
}
