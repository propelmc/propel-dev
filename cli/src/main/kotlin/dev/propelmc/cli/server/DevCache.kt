package dev.propelmc.cli.server

import com.google.gson.Gson
import com.google.gson.JsonParseException
import com.google.gson.reflect.TypeToken
import dev.propelmc.cli.propel.Blob
import dev.propelmc.cli.propel.PropelEnvironment
import dev.propelmc.cli.propel.ResolvedPlugin
import dev.propelmc.cli.util.replaceFile
import dev.propelmc.cli.util.rethrowInterrupt
import java.io.IOException
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

/**
 * What Propel Dev keeps for all of a user's projects. Nothing in it is ever missed: it can be
 * deleted at any time, and what is wrong with it only costs the time it would have saved.
 */
internal class DevCache(
    private val directory: Path,
    /**
     * Whether to start from snapshots that earlier sessions had built. If not, Propel is asked for
     * each again, and so for the newest build of Paper. It is asked once in a session all the same.
     */
    trustsSnapshots: Boolean = true,
) {
  /** Whether the user has asked for new snapshots. */
  val isRefresh = !trustsSnapshots

  /** The jars of plugins from elsewhere. */
  val blobs = BlobCache(directory.resolve("blobs"))

  /** Which snapshot a request came to. */
  val snapshotIds = SnapshotIdCache(directory.resolve("snapshots.json"), trustsSnapshots)

  /** What no upper layer can be made of, and why not. */
  val layerProblems = LayerProblemCache(directory.resolve("layers.json"), trustsSnapshots)

  /** Where the sessions are listed that run. */
  val sessions: Path = directory.resolve("sessions")

  /** Which jars a request came to. */
  val resolvedPlugins = ResolvedPluginCache(directory.resolve("plugins.json"))

  /** The same cache, but for the snapshots that earlier sessions had built. */
  fun withoutSnapshots() = DevCache(directory, trustsSnapshots = false)

  /** Removes the jars that have been here for long, and that no request it knows of came to. */
  fun tidy() = blobs.tidy(keep = resolvedPlugins.digests())

  companion object {
    /** In `propel`'s directory: `PROPEL_HOME`, else `~/.propel` (`%LOCALAPPDATA%\propel`). */
    fun ofThisUser() =
        DevCache(
            (PropelEnvironment().home() ?: Path.of(System.getProperty("user.home"), ".propel"))
                .resolve("dev-cache")
        )
  }
}

/** What a request goes by here: another digest for whatever may get another answer. */
internal fun digestOf(request: Any): String = Blob.of(Gson().toJson(request).toByteArray()).sha256

/** Files by the SHA-256 of their content. One that is here never changes. */
internal class BlobCache(private val directory: Path) {

  /** The file with this digest, if it is here, can be read and still is what it was. */
  fun find(sha256: String): Path? {
    val file = fileOf(sha256)
    return try {
      file.takeIf { Files.isRegularFile(it) && Blob.of(it).sha256 == sha256 }
    } catch (e: IOException) {
      e.rethrowInterrupt()
      null
    }
  }

  /** Whether [file], which came from here, is still what it was. */
  fun isSound(file: Path): Boolean = find(file.fileName.toString().removeSuffix(SUFFIX)) == file

  /**
   * The file with this digest, which [download] gets if it is not here. It is put in its place only
   * once it is complete and has the digest.
   */
  fun get(sha256: String, download: (OutputStream) -> Unit): Path {
    find(sha256)?.let {
      return it
    }
    val target = fileOf(sha256)
    replaceFile(target) { unfinished ->
      Files.newOutputStream(unfinished).use(download)
      val actual = Blob.of(unfinished).sha256
      if (actual != sha256) throw IOException("expected sha256:$sha256, but got sha256:$actual")
    }
    return target
  }

  /**
   * Removes what is older than [KEPT], but for the files with the digests in [keep]. That long, as
   * another session may be about to read a file that nobody remembers yet, or to finish one.
   */
  fun tidy(keep: Set<String>) {
    val kept = keep.map { fileOf(it).fileName.toString() }.toSet()
    val limit = Instant.now().minus(KEPT).toEpochMilli()
    directory
        .toFile()
        .listFiles()
        .orEmpty()
        .filter { it.name !in kept && it.lastModified() < limit }
        .forEach { it.delete() } // What cannot be deleted stays for the next time.
  }

  private fun fileOf(sha256: String): Path {
    require(Blob.isDigest(sha256)) { "not a SHA-256 digest" } // Or it might be any path.
    return directory.resolve("$sha256$SUFFIX")
  }

  private companion object {
    const val SUFFIX = ".jar"
    val KEPT: Duration = Duration.ofDays(30)
  }
}

/**
 * Remembers which snapshot Propel answered a request with, by the request's digest. To ask again,
 * Propel has to look up the newest build of Paper, and would build what it does not have.
 *
 * Only a hint: whoever reads an id here asks Propel whether a server can still start from it.
 */
internal class SnapshotIdCache(file: Path, private val trustsEarlier: Boolean = true) {
  private val hints = HintFile(file)
  private val learned = ConcurrentHashMap.newKeySet<String>()

  fun find(digest: String): String? =
      if (trustsEarlier || digest in learned) hints.find(digest) else null

  fun remember(digest: String, snapshot: String) {
    learned += digest
    hints.remember(digest, snapshot)
  }

  /** The [snapshot] is gone. Another one that somebody has remembered meanwhile stays. */
  fun forget(digest: String, snapshot: String) = hints.forget(digest, snapshot)
}

/**
 * Remembers which plugins did not load into a running server, by the digest of all that such a
 * layer is made of, and the reason. Without it, every session would try once more.
 */
internal class LayerProblemCache(file: Path, private val trustsEarlier: Boolean = true) {
  private val hints = HintFile(file)

  fun find(digest: String): String? = if (trustsEarlier) hints.find(digest) else null

  fun remember(digest: String, reason: String) = hints.remember(digest, reason)
}

/**
 * Remembers which jars Propel answered a request for plugins with, by the request's digest. What
 * has been published under a version stays what it is, or a refresh finds out.
 */
internal class ResolvedPluginCache(file: Path) {
  private val hints = HintFile(file)

  /** In the order of the request. */
  fun find(digest: String): List<ResolvedPlugin>? = hints.find(digest)?.let(::parse)

  /** Those of the jars that all the requests came to. */
  fun digests(): Set<String> = hints.all().flatMap { parse(it).orEmpty() }.map { it.digest }.toSet()

  private fun parse(hint: String): List<ResolvedPlugin>? =
      hint
          .lines()
          .map {
            ResolvedPlugin(filename = it.substringAfter(' '), sha256 = it.substringBefore(' '))
          }
          .takeIf { all -> all.all { it.isSound } }

  fun remember(digest: String, plugins: List<ResolvedPlugin>) =
      hints.remember(digest, plugins.joinToString("\n") { "${it.sha256} ${it.filename}" })
}

/** A few strings by the digest of what they are about. One that cannot be read is empty. */
private class HintFile(private val file: Path) {

  fun find(digest: String): String? = read()[digest]?.takeIf { it.isNotBlank() }

  fun all(): List<String> = read().values.filterNotNull()

  /** One at a time, or the one would put back what the other has read before. */
  @Synchronized
  fun remember(digest: String, hint: String) {
    val known = read()
    if (known[digest] == hint) return
    // The newest last, and the oldest goes first.
    write((known - digest).toList() + (digest to hint))
  }

  @Synchronized
  fun forget(digest: String, hint: String) {
    val known = read()
    if (known[digest] == hint) write((known - digest).toList())
  }

  private fun write(entries: List<Pair<String, String?>>) {
    try {
      replaceFile(file) {
        Files.writeString(it, Gson().toJson(entries.takeLast(MAX_HINTS).toMap()))
      }
    } catch (e: IOException) {
      e.rethrowInterrupt() // Otherwise it is as it was the next time.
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
